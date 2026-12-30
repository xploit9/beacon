package dev.hermes.android.voice

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.telecom.CallEndpointCompat
import dev.hermes.android.R
import dev.hermes.android.core.Scope
import kotlin.math.*
import java.util.Locale

private var callerBitmap: Bitmap? = null
/** The caller on the system call cards: Beacon's own mark in the call screen's gold on its warm black, instead of Android's default lettered circle. */
internal fun callerPerson(context: Context, name: String): Person = Person.Builder().setName(name).setImportant(true).setIcon(IconCompat.createWithBitmap(
    callerBitmap ?: Bitmap.createBitmap(192, 192, Bitmap.Config.ARGB_8888).also { bitmap ->
        val canvas = Canvas(bitmap)
        canvas.drawColor(0xff0b0b0a.toInt())
        ContextCompat.getDrawable(context, R.drawable.ic_beacon_notification)?.mutate()?.let { mark ->
            mark.setTint(0xffd5a64a.toInt())
            mark.setBounds(36, 36, 156, 156)
            mark.draw(canvas)
        }
        callerBitmap = bitmap
    })).build()

/** The floating call window shows. Not while the talk is held: the phone app has the screen then, with its own Mute and End call. */
internal fun overlayOwnsCall(call: CallState, expectedId: String, owner: Scope?, authenticated: Boolean, unlocked: Boolean): Boolean =
    call.active && !call.held && expectedId.isNotBlank() && call.callId == expectedId && authenticated && unlocked &&
        owner != null && call.conversationScope?.let { it.origin == owner.origin && it.owner == owner.owner && it.profile == owner.profile } == true
internal fun normalizedVoiceLevel(level: Float): Float? = level.takeIf { it.isFinite() && it >= 0f }?.coerceAtMost(1f)
internal fun CallState.withOverlayPermission(allowed: Boolean): CallState =
    copy(overlayPermissionMissing = active && callId.isNotBlank() && !allowed)
/** The call's state in one short word: the notification's line, and Android's status chip while no clock runs ([chipText]). */
internal fun CallState.chipWord(): String = when {
    !active -> "Ended"
    held -> "Hold"
    isStarting() -> "Start"
    linkPending -> "Wait"
    else -> "Live"
}
/** When the notification chronometer starts, or zero while a start, hold or reconnect should hide it. */
internal fun CallState.notificationTimerStartedAt(): Long =
    if (active && !held && !linkPending && timerStartedAt() > 0L)
        timerStartedAt() else 0L

/** The instant Android's call-notification chronometer counts from, or null while a start, hold, reconnect or ended call shows no clock. */
internal fun CallState.notificationChronometer(): Long? = notificationTimerStartedAt().takeIf { it > 0L }

/** The status chip's word, or null while the clock runs: Android shows this text instead of the chronometer whenever it is set. */
internal fun CallState.chipText(): String? = chipWord().takeIf { notificationChronometer() == null }

/** Applies the call notification's clock to a builder's three calls: a chronometer while live, no clock for a start, hold or reconnect. */
internal fun applyCallNotificationClock(call: CallState, setWhen: (Long) -> Unit,
    setUsesChronometer: (Boolean) -> Unit, setShowWhen: (Boolean) -> Unit) {
    val chronometer = call.notificationChronometer()
    if (chronometer != null) {
        setWhen(chronometer)
        setUsesChronometer(true)
        setShowWhen(true)
    } else {
        // Android 16's chip for a call counts from this time whatever else is set, and takes zero for the moment of posting: only a negative one draws no clock.
        setWhen(-1L)
        setShowWhen(false)
    }
}
/**
 * The call's state in words. [withTool] puts the tool in use first ("Search messages · Gmail"); the call screen leaves it to the tool card and the
 * overlay to its tool line, so the header and the text box say only the state.
 */
internal fun callStatusLabel(call: CallState, withTool: Boolean = true, localize: (String) -> String = { it }): String {
    val tool = if (withTool) call.toolReceipts.lastOrNull { it.running } else null
    return localize(when {
        call.held -> "Call on hold"
        call.isStarting() -> "Connecting"
        call.active && call.linkPending -> "Reconnecting"
        tool != null -> return tool.chipSubject(localize)
        call.state == "thinking" -> "Thinking"
        call.remoteSpeaking || call.state == "speaking" -> "Speaking"
        call.muted -> "You're muted"
        call.userSpeaking && !call.muted -> "Listening"
        call.state == "listening" -> "Listening"
        else -> call.state.replaceFirstChar { it.titlecase() }
    })
}
/** What stands in Mute's place: a held talk hears nobody, muted or not, so there it is taken up again. */
internal fun CallState.muteLabel(): String = if (held) "Resume" else if (muted) "Unmute" else "Mute"
/** The same place for a screen reader. */
internal fun CallState.microphoneLabel(): String = if (held) "Call on hold" else if (muted) "Microphone muted" else "Microphone active"
/** Every fixed English label that reaches uiText through a variable ([callStatusLabel], [muteLabel], [transcriptLabel], the call history error), so the translation test can read them. */
internal val CallStrings = listOf(
    "Resume", "Unmute", "Mute", "Microphone muted", "Microphone active",
    "Call on hold", "Connecting", "Reconnecting", "Thinking", "Speaking", "You're muted", "Listening", "Idle", "Ending",
    "Live", "Hold", "Wait", "Start", "Ended",
    "Phone", "Speaker", "Headset", "Bluetooth",
    "Some of this call wasn't saved to the chat", "Saving to the chat",
    "Call history unavailable", "Rejoin", "Call again", CALL_DROPPED, CALL_VOICE_STOPPED,
)
/** The three state transitions of a live call that earn one distinct buzz. */
internal enum class CallHapticEvent { Live, Approval, Dropped }

/** Turns call snapshots into transition events once for the call lifetime, including while the screen is not showing it. */
internal class CallHapticTracker {
    private var callId = ""
    private var liveAnnounced = false
    private var lineUp = false
    private val approvals = HashSet<String>()

    fun observe(call: CallState): List<CallHapticEvent> {
        if (call.callId != callId) {
            callId = call.callId; liveAnnounced = false; lineUp = false; approvals.clear()
        }
        if (!call.active) { lineUp = false; return emptyList() }
        val events = ArrayList<CallHapticEvent>(3)
        val dropped = lineUp && (call.hermesUnreachable || call.linkPending)
        if (dropped) { lineUp = false; events += CallHapticEvent.Dropped }
        val live = call.state in setOf("listening", "speaking", "thinking") && !call.hermesUnreachable
        if (live) {
            if (!liveAnnounced) { liveAnnounced = true; events += CallHapticEvent.Live }
            lineUp = true
        }
        var appeared = false
        call.toolApprovals.forEach { approval ->
            val key = approval.requestId.ifBlank { approval.proposalId }
            if (key.isNotBlank() && approvals.add(key)) appeared = true
        }
        if (appeared) events += CallHapticEvent.Approval
        return events
    }
}
internal fun CallState.notificationKey() = Triple(callNotificationLine(this), notificationChronometer(), chipText())
internal fun CallState.retrySharing(expected: String, granted: Boolean) =
    granted && active && expected.isNotBlank() && callId == expected && linkPending

/** The ongoing call's one content line; [caller] is filled by [callText]. */
internal fun callNotificationLine(call: CallState, starting: Boolean = false,
    retainedCameraWarning: Boolean = false, muted: Boolean = call.muted): String = when {
    starting -> if (call.active) "Connecting to {0}" else "Call cancelled"
    retainedCameraWarning -> "Stop Beacon in Android to close it."
    call.toolApprovals.isNotEmpty() -> "Action needs approval. Open Beacon to review."
    call.screenStopPending -> "Screen may still be shared. Tap to stop."
    call.screenSharing -> "Screen sharing with {0}"
    call.cameraStopPending -> "Camera may still be on. Tap to stop."
    call.held -> "Call on hold"
    muted -> "Microphone muted"
    call.isStarting() -> "Connecting to {0}"
    call.active && call.linkPending -> "Reconnecting to {0}"
    else -> call.chipWord()
}
/** The short visible name of an Android call endpoint. */
internal fun speakerRouteLabel(type: Int, name: String = ""): String = when (type) {
    CallEndpointCompat.TYPE_EARPIECE -> "Phone"
    CallEndpointCompat.TYPE_SPEAKER -> "Speaker"
    CallEndpointCompat.TYPE_WIRED_HEADSET -> "Headset"
    CallEndpointCompat.TYPE_BLUETOOTH -> "Bluetooth"
    else -> when (name.trim().lowercase(Locale.ROOT)) {
        "earpiece", "phone" -> "Phone"
        "wired headset", "headset" -> "Headset"
        "bluetooth" -> "Bluetooth"
        else -> "Speaker"
    }
}
internal fun CallState.speakerControlLabel(): String =
    routes.firstOrNull { it.id == route }?.let { speakerRouteLabel(it.type, it.name) } ?: "Speaker"
internal fun callTimerLabel(startedAtMillis: Long, nowMillis: Long): String {
    val elapsedSeconds = (if (startedAtMillis > 0) nowMillis - startedAtMillis else 0).coerceAtLeast(0) / 1000
    return String.format(Locale.ROOT, "%02d:%02d", elapsedSeconds / 60, elapsedSeconds % 60)
}
internal fun CallState.voiceAmplitude(): Float {
    if (!active || held || linkPending) return 0f
    fun speech(level: Float?, speaking: Boolean, fallback: Float): Float = if (!speaking) 0f else
        if (level == null) fallback else (sqrt(normalizedVoiceLevel(level) ?: 0f)*1.7f).coerceAtMost(1f)
    return max(speech(remoteAudioLevel,remoteSpeaking || state == "speaking",.55f),
        speech(localAudioLevel,userSpeaking && !muted,.45f))
}
/** Independent cadence prevents SDK local callbacks from starving remote levels, or vice versa. */
internal class VoiceLevelCadence {
    private var localAt = Long.MIN_VALUE
    private var remoteAt = Long.MIN_VALUE
    @Synchronized fun accept(local: Boolean, now: Long): Boolean {
        val last = if(local) localAt else remoteAt
        if(last != Long.MIN_VALUE && now-last < 40) return false
        if(local) localAt=now else remoteAt=now
        return true
    }
}
internal fun CallState.latestCaption(role: String): String = if (!active) "" else
    transcripts.lastOrNull { it.role == role }?.takeIf { !it.interrupted }?.text?.take(1400).orEmpty()
internal fun CallState.latestCaptionLine(role: String): CallTranscript? = if (!active) null else
    transcripts.lastOrNull { it.role == role }?.takeIf { !it.interrupted }
internal class FailedCallRedirect {
    private var handledId = ""
    fun claim(call: CallState): Boolean {
        if (call.callId.isBlank() || call.callId == handledId || call.failedCallConversation(call.callId) == null) return false
        handledId = call.callId
        return true
    }
}
internal const val persistentCallNavigationWidthDp = 336f
internal const val callContentMinimumWidthDp = 420f
internal fun persistentCallNavigation(widthDp: Float, fontScale: Float): Boolean =
    dev.hermes.android.ui.windowClasses(widthDp, 0f).width == dev.hermes.android.ui.WindowWidth.Expanded && widthDp - persistentCallNavigationWidthDp >= callContentMinimumWidthDp * fontScale.coerceIn(1f, 1.4f)
internal fun clampBubblePosition(x: Int, y: Int, width: Int, height: Int, screenWidth: Int, screenHeight: Int, top: Int, bottom: Int): Pair<Int, Int> =
    x.coerceIn(0, (screenWidth-width).coerceAtLeast(0)) to y.coerceIn(top.coerceAtLeast(0), (screenHeight-height-bottom).coerceAtLeast(top.coerceAtLeast(0)))
