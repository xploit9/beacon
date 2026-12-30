package dev.hermes.android.voice

/**
 * A call's start milestones, each with its own bit (round 3, idea 398): 1 Hermes granted it, 2 the voice socket opened, 4 live.
 * They arrive in any order — a warm provider socket usually opens before Hermes admits the call — so each is recorded on its own
 * and a dot can only claim an event that really happened.
 */
internal const val CALL_STAGE_HERMES = 1
internal const val CALL_STAGE_VOICE = 2
internal const val CALL_STAGE_LIVE = 3

/** The bit a milestone owns; a stage never sets another stage's bit. */
private fun stageBit(stage: Int): Int = 1 shl (stage.coerceIn(CALL_STAGE_HERMES, CALL_STAGE_LIVE) - 1)

/**
 * Records the one milestone that just happened; the dot count is how many are set, so the dots still fill left to right, one real
 * event at a time, and the timer's origin is laid down when the live bit lands.
 */
internal fun CallState.advanceStartStage(stage: Int, now: Long = System.currentTimeMillis()): CallState {
    if (!active) return this
    val bit = stageBit(stage)
    if (startStages and bit != 0) return this
    val stages = startStages or bit
    return copy(startStages = stages, startStage = Integer.bitCount(stages), liveAt = if (isLiveStage(stages) && liveAt == 0L) now else liveAt)
}

private fun isLiveStage(states: Int): Boolean = states and stageBit(CALL_STAGE_LIVE) != 0

/** The call's state change, recording the live stage and the timer's origin the first time it leaves connecting. */
internal fun CallState.withCallState(next: String, now: Long = System.currentTimeMillis()): CallState {
    val live = next == "listening" || next == "speaking" || next == "thinking"
    val advanced = if (live) advanceStartStage(CALL_STAGE_LIVE, now) else this
    return advanced.copy(state = next)
}

/**
 * The word a live event may claim: Hermes' grant is what makes a call real, so until it lands every live event stays Connecting
 * (review Should 1). A provider's greeting can finish, or be interrupted, before the grant returns.
 */
internal fun CallState.admittedState(next: String, admitted: Boolean): String =
    if (admitted || next !in LIVE_STATES) next else "connecting"

private val LIVE_STATES = setOf("listening", "speaking", "thinking")

/** Where the running timer starts: zero until the call is live, so connecting never shows a clock running. */
internal fun CallState.timerStartedAt(): Long = when {
    liveAt > 0L -> liveAt
    active && !isLiveStage(startStages) && linkPending -> 0L
    else -> startedAt
}

/** True while the call is still moving through its three start stages; the header draws the three dots in place of the timer. */
internal fun CallState.isStarting(): Boolean = active && !isLiveStage(startStages) && linkPending
