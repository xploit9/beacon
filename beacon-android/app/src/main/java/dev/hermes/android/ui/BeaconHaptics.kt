package dev.hermes.android.ui

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.ChatState
import dev.hermes.android.voice.hapticsEnabled
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import org.json.JSONObject

/** The shortest gap between two app moments; a burst becomes one buzz. */
internal const val HapticGapMillis = 1_500L

/** How long a watched job must run before finishing is worth a buzz; exactly five seconds stays quiet. */
internal const val WatchedJobSeconds = 5L

/**
 * The haptic vocabulary: five direct taps and three app moments. There is deliberately no kind for a
 * passive event, so a learning note, a scheduled post or another chat's reply cannot buzz by mistake.
 */
internal enum class BeaconHaptic { Send, ToggleOn, ToggleOff, Allow, Deny, NeedsYou, Finished, Failed }

/** App moments fire at most once in [gapMillis]; at exactly the gap they may fire again. */
internal class HapticGate(private val gapMillis: Long = HapticGapMillis) {
    private var last = Long.MIN_VALUE

    fun ask(now: Long): Boolean {
        if (last != Long.MIN_VALUE && now - last < gapMillis) return false
        last = now
        return true
    }
}

/**
 * A tap is the owner's decision: every enabled tap buzzes at once, with no shared cooldown.
 * [needsYou], [finished] and [failed] are app moments and share one [HapticGate]. Passive events have no method.
 */
internal class BeaconHaptics(
    private val enabled: Boolean,
    private val gate: HapticGate = HapticGate(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val fire: (BeaconHaptic) -> Unit,
) {
    fun send(): Boolean = emit(BeaconHaptic.Send)
    fun toggled(on: Boolean): Boolean = emit(if (on) BeaconHaptic.ToggleOn else BeaconHaptic.ToggleOff)
    fun allow(): Boolean = emit(BeaconHaptic.Allow)
    fun deny(): Boolean = emit(BeaconHaptic.Deny)

    /** Something waiting for the owner arrived in the open chat. */
    fun needsYou(): Boolean = moment(BeaconHaptic.NeedsYou)

    /** A job the owner watched for more than [WatchedJobSeconds]; [startedAgoSeconds] is rounded up. */
    fun finished(startedAgoSeconds: Long): Boolean = startedAgoSeconds > WatchedJobSeconds && moment(BeaconHaptic.Finished)

    /** The owner's own turn failed. */
    fun failed(): Boolean = moment(BeaconHaptic.Failed)

    private fun emit(kind: BeaconHaptic): Boolean {
        if (!enabled) return false
        fire(kind)
        return true
    }

    private fun moment(kind: BeaconHaptic): Boolean {
        if (!enabled || !gate.ask(clock())) return false
        fire(kind)
        return true
    }
}

/** Android's touch-feedback setting decides whether anything buzzes; a missing setting reads as on, as the calls helper does. */
@Composable
internal fun rememberBeaconHaptics(enabled: Boolean = hapticsEnabled(LocalContext.current)): BeaconHaptics {
    val feedback = LocalHapticFeedback.current
    val gate = remember { HapticGate() }
    return remember(enabled, feedback, gate) { BeaconHaptics(enabled, gate, fire = feedback.rememberPerform()) }
}

/** Maps the direct taps and app moments onto Android's distinct system haptics. */
internal fun HapticFeedback.rememberPerform(): (BeaconHaptic) -> Unit = { kind ->
    performHapticFeedback(
        when (kind) {
            BeaconHaptic.Send, BeaconHaptic.Allow, BeaconHaptic.Finished -> HapticFeedbackType.Confirm
            BeaconHaptic.Deny, BeaconHaptic.Failed -> HapticFeedbackType.Reject
            BeaconHaptic.ToggleOn -> HapticFeedbackType.ToggleOn
            BeaconHaptic.ToggleOff -> HapticFeedbackType.ToggleOff
            BeaconHaptic.NeedsYou -> HapticFeedbackType.GestureThresholdActivate
        }
    )
}

/** One fresh app moment seen in the open chat. Passive events have no value. */
internal sealed interface ChatHapticMoment {
    data object NeedsYou : ChatHapticMoment
    data class WatchedJobFinished(val startedAgoSeconds: Long) : ChatHapticMoment
    data object Failed : ChatHapticMoment
}

/**
 * Watches one open chat's state for row 330's three app moments: a waiting prompt arriving, a reply the
 * owner watched finish after more than five seconds, and a failed turn. The first snapshot primes the
 * tracker, so reopening a chat never buzzes for anything that was already there. A not-ready snapshot
 * (the empty reconnect placeholder or the kept cached copy) resets the tracker; the first ready snapshot
 * primes it for real. Learning notes, cron posts and another chat's rows change none of the tracked
 * items, so they stay quiet.
 */
internal class BeaconChatMoments {
    private var primed = false
    private var session = ""
    private var previous: ChatState? = null
    private var prompts: Set<String> = emptySet()
    private var failed: Set<String> = emptySet()
    private var stream = ""
    private var streamStartedAt = 0L
    private var previousAssistantIds: Set<String> = emptySet()

    fun observe(state: ChatState, now: Long): List<ChatHapticMoment> {
        // A not-ready snapshot is not a history to compare against: prime again on the first ready one,
        // so old failures and already-waiting prompts never buzz when the real history lands.
        if (!state.projectionReady) {
            primed = false
            session = state.sessionId
            previous = state
            return emptyList()
        }
        if (!primed || state.sessionId != session) {
            primed = true
            session = state.sessionId
            previous = state
            prompts = promptIds(state)
            failed = failedIds(state)
            stream = state.streamId
            streamStartedAt = if (stream.isNotBlank()) now else 0L
            previousAssistantIds = assistantIds(state)
            return emptyList()
        }
        if (sameInputs(state)) return emptyList()
        previous = state
        val moments = mutableListOf<ChatHapticMoment>()
        val currentPrompts = promptIds(state)
        if ((currentPrompts - prompts).isNotEmpty()) moments += ChatHapticMoment.NeedsYou
        prompts = currentPrompts
        val currentFailed = failedIds(state)
        val newFailed = currentFailed - failed
        if (newFailed.isNotEmpty()) moments += ChatHapticMoment.Failed
        failed = currentFailed
        if (state.streamId.isNotBlank()) {
            if (state.streamId != stream) {
                stream = state.streamId
                streamStartedAt = now
                previousAssistantIds = assistantIds(state)
            }
        } else if (stream.isNotBlank()) {
            val completed = completedReplyIdAfter(state.messages, previousAssistantIds)
            val stopped = completed != null && state.messages.firstOrNull { it.id == completed }?.interrupted == true
            val seconds = ((now - streamStartedAt).coerceAtLeast(0L) + 999L) / 1000L
            if (newFailed.isEmpty() && completed != null && !stopped) {
                moments += ChatHapticMoment.WatchedJobFinished(seconds)
            }
            stream = ""
            streamStartedAt = 0L
            previousAssistantIds = emptySet()
        }
        return moments
    }

    /** Cheap rejection of live-text frames: nothing this observer reads changed since the last snapshot. */
    private fun sameInputs(state: ChatState): Boolean {
        val before = previous ?: return false
        return state.messages === before.messages && state.approval === before.approval && state.clarification === before.clarification &&
            state.connection === before.connection && state.waitingApprovals === before.waitingApprovals &&
            state.waitingClarifications === before.waitingClarifications && state.streamId == stream
    }

    private fun promptIds(state: ChatState): Set<String> = buildSet {
        (listOfNotNull(state.approval) + state.waitingApprovals).forEach { p ->
            approvalId(p).takeIf(String::isNotBlank)?.let { add("approval:$it") }
        }
        (listOfNotNull(state.clarification) + state.waitingClarifications).forEach { p ->
            clarifyId(p).takeIf(String::isNotBlank)?.let { add("clarify:$it") }
        }
        state.connection?.let { p -> p.optString("op_id").takeIf(String::isNotBlank)?.let { add("connection:$it") } }
    }

    private fun approvalId(p: JSONObject): String = p.optString("approval_id").ifBlank { p.optString("id") }
    private fun clarifyId(p: JSONObject): String = p.optString("clarify_id").ifBlank { p.optString("id") }
    private fun failedIds(state: ChatState): Set<String> = state.messages.filter { it.displayKind == "failed_turn" }.mapTo(mutableSetOf()) { it.id }
    private fun assistantIds(state: ChatState): Set<String> = state.messages.filter { it.role == "assistant" }.mapTo(mutableSetOf()) { it.id }
}

/** Asks for each fresh app moment; the shared gate turns a burst into one buzz. */
internal fun applyChatMoments(moments: List<ChatHapticMoment>, haptics: BeaconHaptics) {
    moments.forEach { moment ->
        when (moment) {
            ChatHapticMoment.NeedsYou -> haptics.needsYou()
            is ChatHapticMoment.WatchedJobFinished -> haptics.finished(moment.startedAgoSeconds)
            ChatHapticMoment.Failed -> haptics.failed()
        }
    }
}

/**
 * Wires the open chat's moments to the kit's haptics while the screen is resumed. Leaving the screen or
 * backgrounding it cancels the collection; coming back primes on the newest state, so nothing that
 * happened while away buzzes on return.
 */
@Composable
internal fun BeaconChatMomentHaptics(chat: StateFlow<ChatState>, sessionId: String) {
    val haptics = rememberUpdatedState(rememberBeaconHaptics())
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(lifecycle, sessionId) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            val moments = BeaconChatMoments()
            chat.collect { state ->
                applyChatMoments(moments.observe(state, SystemClock.elapsedRealtime()), haptics.value)
            }
        }
    }
}
