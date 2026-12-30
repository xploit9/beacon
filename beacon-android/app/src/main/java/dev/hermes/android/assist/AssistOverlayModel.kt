package dev.hermes.android.assist

import dev.hermes.android.ChatState
import dev.hermes.android.fileNotSent
import dev.hermes.android.data.APP_CONNECTION_ERROR
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.rows
import dev.hermes.android.ui.BeaconDustMood
import dev.hermes.android.ui.presenceState
import dev.hermes.android.ui.sphere.SphereState
import dev.hermes.android.voice.CALL_DROPPED
import dev.hermes.android.voice.CALL_HERMES_NO_ANSWER
import dev.hermes.android.voice.CALL_MIC_FAILED
import dev.hermes.android.voice.CALL_SIGN_IN_EXPIRED
import dev.hermes.android.voice.CALL_VOICE_NO_ANSWER
import dev.hermes.android.voice.CALL_VOICE_STOPPED
import dev.hermes.android.voice.CallState
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.CallTranscript
import kotlinx.coroutines.delay

/**
 * Beacon's assistant overlay as plain state: what is on screen, what the dust does and what the lock screen may show. The session
 * feeds it events; the overlay only draws it. Nothing here touches Android, so every rule is checked on the JVM.
 */

/**
 * The overlay's main surface: the pill alone, a written answer above it, or a live conversation. The pill, the text box, stays in
 * all three; live, its orb shows the conversation and the captions sit above it. There is no surface of its own for a call.
 */
internal enum class OverlaySurface { Pill, Answer, Live }

/** The window's own life: rising in, open, falling away. */
internal enum class OverlayPhase { Summoning, Open, Dismissing, Hidden }

/**
 * One short line the overlay shows instead of failing quietly. Each has one action, if any. [Unlock] is the locked phone's: the
 * conversation turned something private away (see [unlockAsked]), and the unlock lets it go on.
 */
internal enum class OverlayLine { Microphone, VoiceKey, SignIn, NotHeard, NoRecognizer, NotSent, Queued, CallFailed, Waiting, Unlock }

/**
 * Why a call didn't start or dropped, for the reasons the call words itself ([full] is its constant in DirectVoice.kt, or the app's
 * line for a Hermes it cannot reach, which the call's grant and a press that found no Hermes both use).
 * The overlay's line says only the short form, next to the one action; any other reason is the plain "Couldn't start the call".
 */
internal enum class CallReason(val full: String) {
    HermesNoAnswer(CALL_HERMES_NO_ANSWER),
    HermesUnreachable(APP_CONNECTION_ERROR),
    VoiceNoAnswer(CALL_VOICE_NO_ANSWER),
    MicFailed(CALL_MIC_FAILED),
    Dropped(CALL_DROPPED),
    VoiceStopped(CALL_VOICE_STOPPED),
    SignInExpired(CALL_SIGN_IN_EXPIRED),
    GeminiRetry(dev.hermes.android.voice.providerRejectionMessage("gemini", "")),
    GrokRetry(dev.hermes.android.voice.providerRejectionMessage("grok", "")),
    OpenAiRetry(dev.hermes.android.voice.providerRejectionMessage("openai", "")),
}

/**
 * Whether a call that failed for [reason] is tried once more by itself. Not a sign-in that expired or a microphone that failed, and not a
 * Hermes that cannot be reached or did not answer: the call already waited its whole time, so a second start would only say the same later
 * (device round 4, F3; row 497). Two starts say "Hermes didn't answer" at once and lose their second try with it: a server error from a plugin
 * that has not shown it takes a repeated start, and a chat context that fails on a phone with its own voice key. Call again is there for both.
 */
internal fun retryableCallFailure(reason: CallReason?): Boolean =
    reason !in setOf(CallReason.SignInExpired, CallReason.MicFailed, CallReason.HermesUnreachable, CallReason.HermesNoAnswer)

/**
 * The [CallReason] a call service's [reason] words, or null for any other. The service puts its line in the phone's language before
 * the call state carries it, so [spellings] gives every wording of a constant that may arrive (its English and its translation).
 */
internal fun callReason(reason: String, spellings: (String) -> Collection<String> = { emptyList() }): CallReason? {
    val text = reason.trim()
    if (text.isEmpty()) return null
    return CallReason.entries.firstOrNull { text == it.full || spellings(it.full).any { spelling -> text == spelling.trim() } }
}

/** One question asked in the overlay and its reply as it streams. */
internal data class OverlayAsk(
    val question: String,
    val withScreen: Boolean = false,
    val answer: String = "",
    val streaming: Boolean = true,
    val failed: Boolean = false,
    /** The conversation the question went to; empty until it is handed over. */
    val sessionId: String = "",
) {
    /** Neither Hermes nor the chat's queue holds the question yet: the next one waits in the field. */
    val handing get() = streaming && sessionId.isEmpty()
}

internal data class AssistOverlayState(
    val surface: OverlaySurface = OverlaySurface.Pill,
    val phase: OverlayPhase = OverlayPhase.Hidden,
    val dictating: Boolean = false,
    /** What dictation has heard so far, shown in the field while the owner talks. */
    val heard: String = "",
    val ask: OverlayAsk? = null,
    val line: OverlayLine? = null,
    /** Why the last call couldn't start, when it was one of the reasons the call service words; null for any other. */
    val callFailure: CallReason? = null,
    /** The provider's refusal as the call worded it, when Voice settings holds its fix; blank for any other failure. */
    val callRefusal: String = "",
    /** Bumped on every summon, so the summon animation and the first-frame report run once per show. */
    val shows: Int = 0,
)

internal sealed interface OverlayEvent {
    /** The assist gesture (or an unlock that brings the same answer back). [fresh] clears the last question. Locked or not, a show is the same. */
    data class Show(val fresh: Boolean, val callActive: Boolean) : OverlayEvent
    data object Summoned : OverlayEvent
    data object DictationStarted : OverlayEvent
    data class Heard(val text: String) : OverlayEvent
    data object DictationStopped : OverlayEvent
    data class Asked(val question: String, val withScreen: Boolean) : OverlayEvent
    /** The reply so far; [accepted] once Hermes shows it holds the question. */
    data class Progress(val answer: String, val streaming: Boolean, val accepted: Boolean = true) : OverlayEvent
    data object NotSent : OverlayEvent
    data object LiveStarted : OverlayEvent
    data object LiveEnded : OverlayEvent
    data class Line(val line: OverlayLine?) : OverlayEvent
    /** A call didn't start or dropped while connecting; [reason] is null for any reason the overlay has no short line for. */
    data class CallFailed(val reason: CallReason?, val refusal: String = "") : OverlayEvent
    data object CloseCard : OverlayEvent
    data object Dismiss : OverlayEvent
    data object Hidden : OverlayEvent
}

internal fun reduce(state: AssistOverlayState, event: OverlayEvent): AssistOverlayState = when (event) {
    is OverlayEvent.Show -> {
        // A new press forgets the last question, unless it is still on its way.
        val base = if (event.fresh && state.ask?.handing != true) AssistOverlayState(shows = state.shows) else state.copy(dictating = false, heard = "")
        base.copy(
            phase = OverlayPhase.Summoning, shows = state.shows + 1,
            // A call that is running is what the owner comes back to; otherwise the last answer, or the bare pill.
            surface = if (event.callActive) OverlaySurface.Live else base.cardOrPill(),
            // An unlock line left from an earlier show is gone: a show starts a conversation (or joins one) that asks for it again if it must.
            line = if (base.line == OverlayLine.Unlock) null else base.line,
        )
    }
    OverlayEvent.Summoned -> if (state.phase == OverlayPhase.Summoning) state.copy(phase = OverlayPhase.Open) else state
    OverlayEvent.DictationStarted -> state.copy(dictating = true, heard = "", line = null)
    is OverlayEvent.Heard -> if (state.dictating) state.copy(heard = event.text) else state
    OverlayEvent.DictationStopped -> state.copy(dictating = false, heard = "")
    is OverlayEvent.Asked -> state.copy(
        surface = if (state.surface == OverlaySurface.Live) OverlaySurface.Live else OverlaySurface.Answer,
        ask = OverlayAsk(event.question.trim(), event.withScreen), dictating = false, heard = "", line = null,
    )
    is OverlayEvent.Progress -> state.ask?.let { ask ->
        when {
            // A question that timed out stays "Couldn't send" until Hermes shows it holds it after all.
            ask.failed && !event.accepted -> state
            // Then the late reply takes the line's place and the card comes back: it was sent.
            else -> state.copy(ask = ask.copy(answer = event.answer, streaming = event.streaming, failed = false),
                surface = if (ask.failed && state.surface == OverlaySurface.Pill) OverlaySurface.Answer else state.surface,
                line = if (ask.failed && (state.line == OverlayLine.NotSent || state.line == OverlayLine.Queued)) null else state.line)
        }
    } ?: state
    // The question goes back in the field and the line offers Try again; no empty card repeats it.
    OverlayEvent.NotSent -> state.ask?.let {
        state.copy(ask = it.copy(streaming = false, failed = true), line = OverlayLine.NotSent, surface = if (state.surface == OverlaySurface.Live) OverlaySurface.Live else OverlaySurface.Pill)
    } ?: state
    OverlayEvent.LiveStarted -> state.copy(surface = OverlaySurface.Live, dictating = false, heard = "", line = null, callFailure = null)
    // The unlock line belongs to the conversation that asked for it.
    OverlayEvent.LiveEnded -> if (state.surface == OverlaySurface.Live) state.copy(surface = state.cardOrPill(), line = if (state.line == OverlayLine.Unlock) null else state.line) else state
    is OverlayEvent.Line -> state.copy(line = event.line, callFailure = null, callRefusal = "", dictating = if (event.line != null) false else state.dictating)
    is OverlayEvent.CallFailed -> state.copy(line = OverlayLine.CallFailed, callFailure = event.reason, callRefusal = event.refusal, dictating = false)
    OverlayEvent.CloseCard -> if (state.surface == OverlaySurface.Answer) state.copy(surface = OverlaySurface.Pill, ask = null, line = null) else state.copy(line = null)
    OverlayEvent.Dismiss -> if (state.phase == OverlayPhase.Hidden) state else state.copy(phase = OverlayPhase.Dismissing, dictating = false, heard = "")
    // A closed overlay holds no conversation: the dust falls away with its captions still up, and once it is gone nothing is live.
    OverlayEvent.Hidden -> state.copy(phase = OverlayPhase.Hidden, dictating = false, heard = "", surface = if (state.surface == OverlaySurface.Live) state.cardOrPill() else state.surface)
}

/** The answer card when an answered (or still answering) question is held; the bare pill when there is none, or it never left. */
private fun AssistOverlayState.cardOrPill(): OverlaySurface = if (ask != null && !ask.failed) OverlaySurface.Answer else OverlaySurface.Pill

/** What the dust does for [state]; [call] is the live call's own state while the overlay holds one. */
internal fun dustMood(state: AssistOverlayState, call: SphereState? = null): BeaconDustMood = when {
    state.phase == OverlayPhase.Summoning -> BeaconDustMood.Summon
    state.phase == OverlayPhase.Dismissing || state.phase == OverlayPhase.Hidden -> BeaconDustMood.Dismiss
    state.surface == OverlaySurface.Live -> when (call) {
        SphereState.Listening -> BeaconDustMood.Listening
        SphereState.Thinking -> BeaconDustMood.Thinking
        SphereState.Speaking, SphereState.Streaming -> BeaconDustMood.Speaking
        else -> BeaconDustMood.Idle
    }
    state.dictating -> BeaconDustMood.Listening
    state.ask?.streaming == true -> if (state.ask.answer.isBlank()) BeaconDustMood.Thinking else BeaconDustMood.Speaking
    else -> BeaconDustMood.Idle
}

/**
 * Whether the overlay keeps the screen on: while it listens, holds a live call that is not [quiet], works on an answer, the answer was just finished
 * ([reading]), or the owner touched, typed or summoned it a moment ago ([idleHold], see [holdWhileIdle]). The lock screen otherwise
 * sleeps ten seconds after it wakes, which would hide an answer mid-sentence or an overlay the owner paused to think over.
 */
internal fun keepsScreenOn(state: AssistOverlayState, reading: Boolean, idleHold: Boolean = false, quiet: Boolean = false): Boolean = state.phase != OverlayPhase.Hidden &&
    (state.dictating || (state.surface == OverlaySurface.Live && !quiet) || state.ask?.streaming == true || (reading && state.ask != null) || idleHold)

/** How long an open, idle overlay keeps the screen on after the last interaction; then the phone sleeps as it normally does. */
internal const val IDLE_HOLD_MILLIS = 30_000L

/**
 * The idle hold: [hold] is true from the start until [millis] after the last interaction ([lastInteraction], in the clock [now] reads),
 * then false. It is read again after each wait, so an interaction in the meantime (a touch, typing) extends the hold.
 */
internal suspend fun holdWhileIdle(now: () -> Long, lastInteraction: () -> Long, hold: (Boolean) -> Unit, millis: Long) {
    hold(true)
    while (true) {
        val left = lastInteraction() + millis - now()
        if (left <= 0L) break
        delay(left)
    }
    hold(false)
}

// --- the lock screen ---

/*
 * The lock-screen rule, one rule for everything the overlay and its conversations show or do ("Talk now, unlock for private", owner
 * decision of 4 Nov, which replaced the 3 Nov rule that a locked show only asked for the unlock):
 *  - One live read. The text gates (the owner's words, the typed question and an unsent one in the text box, the tool line, a written
 *    answer, the approval card) all read [overlayLocked]: what the lock broadcasts last said, or the lock screen right now
 *    (deviceLockedNow), whichever says locked. None reads the broadcasts alone.
 *  - The side button always starts the conversation, locked or not, at its first frame ([firstFrame]); a phone that locks while it
 *    starts or runs does not end it, and the overlay stays with it. Locked, the text box stays inert: a written question, dictation, a chip and a written answer all go
 *    through the assistant's chat, with its memory and history, so each waits for the unlock.
 *  - A conversation is TRUSTED when it started on an unlocked phone, or the phone has been unlocked at any time since (a live read at
 *    its start, the unlock broadcast, or a read when a tool runs: voice/CallTrust.kt). One that starts locked talks, but is told
 *    nothing private (no memory, history or profile in its brief), every tool, Hermes' and the phone's, answers
 *    "Unlock your phone first." without reading anything, nothing opens the camera or the screen, and its words and tool use are not
 *    drawn over the lock screen: Unlock stands there alone, as in a talk the phone locked under. When it turns something private away the model says so, and the overlay shows the same line with
 *    Unlock ([unlockAsked]).
 *  - The unlock makes the conversation trusted and it goes on: its live session is replaced by one set up with the owner's memory and
 *    tools, and a request that was turned away is carried out or asked for again in one short line.
 *  - Once trusted it stays trusted for that conversation, even if the screen locks again (a call in a pocket keeps working). An
 *    approval still needs the unlocked screen to tap, as before.
 *  - Lock Beacon due as the overlay opens over an open phone counts as the lock screen. Its Unlock opens Beacon, whose own unlock makes the conversation trusted.
 *  - "Personal info when locked" on, the text box, a written answer, the chips and an approval work on the lock screen as on an unlocked phone.
 */

/** How much of the window's top lets touches through: in a conversation on an unlocked phone the height of a [banner], never Beacon's own [glass]. */
internal fun bannerRoom(state: AssistOverlayState, locked: Boolean, banner: Float, glass: Float): Int =
    if (state.surface == OverlaySurface.Live && state.phase == OverlayPhase.Open && !locked) minOf(banner, glass).toInt() else 0

/** The lock state every private surface of the overlay reads: the lock broadcasts' last word, or the lock screen right now. */
internal fun overlayLocked(cached: Boolean, keyguardNow: Boolean): Boolean = cached || keyguardNow

/**
 * Whether a written answer may show. Locked, every answer waits for an unlock: questions go into the assistant's ongoing chat,
 * which carries its history and memory, so no rule about the reply can tell a private answer from a plain one.
 */
internal enum class AnswerReveal { Shown, UnlockToSee }

internal fun answerReveal(locked: Boolean): AnswerReveal = if (locked) AnswerReveal.UnlockToSee else AnswerReveal.Shown

/** What the answer card shows under the question. */
internal enum class AnswerBody { Thinking, Locked, Text, Empty }

/** Locked, the card thinks while the reply streams and then shows the lock row: never a word of the reply before an unlock. */
internal fun answerBody(locked: Boolean, ask: OverlayAsk): AnswerBody = when {
    ask.failed -> AnswerBody.Empty
    ask.streaming -> if (locked || ask.answer.isBlank()) AnswerBody.Thinking else AnswerBody.Text
    answerReveal(locked) == AnswerReveal.UnlockToSee -> AnswerBody.Locked
    ask.answer.isNotBlank() -> AnswerBody.Text
    else -> AnswerBody.Empty
}

/**
 * The question line the answer card draws. The question is the owner's own typed words, as private as the reply: locked, none of it is
 * drawn (the state keeps it, so the card comes back whole after the unlock) and the unlock row is all the card says.
 */
internal fun answerQuestion(locked: Boolean, ask: OverlayAsk): String = if (locked) "" else ask.question

/**
 * Everything the overlay can do. Locked, asking and dictating wait for the unlock (both end in the assistant's chat, which carries the
 * owner's memory and history), and so does anything that opens the app or a settings screen. Talking and closing always work.
 */
internal enum class OverlayAction { Ask, Dictate, Live, Type, CloseCard, Dismiss, OpenInBeacon, ContinueChat, OpenWaiting, Reveal, Settings }

internal fun needsUnlock(action: OverlayAction, locked: Boolean): Boolean = locked && action in setOf(
    OverlayAction.Ask, OverlayAction.Dictate,
    OverlayAction.OpenInBeacon, OverlayAction.ContinueChat, OverlayAction.OpenWaiting, OverlayAction.Reveal, OverlayAction.Settings,
)

/**
 * Whether the overlay says to unlock: the live conversation turned something private away since the show ([asks] now, [seen] then) and
 * the phone is still [locked]. Nothing else asks, so a locked conversation that only talks is left alone.
 */
internal fun unlockAsked(asks: Int, seen: Int, locked: Boolean, live: Boolean): Boolean = asks > seen && locked && live

/**
 * Whether the text box is inert: locked with no conversation running, nothing is typed, sent or dictated (the orb beside it talks). A
 * running conversation takes typed turns locked too, as it hears what is said: one that started locked knows nothing private until the unlock,
 * one that was trusted before the lock stays trusted. Neither the turns nor the answers are drawn there. Words left unsent when the lock came up
 * are not among them ([AssistOverlayController] puts them aside).
 */
internal fun pillInert(locked: Boolean, live: Boolean): Boolean = locked && !live

/** What the first frame of a show leads to. */
internal enum class FirstFrame {
    /** Locked and nothing to start (a re-show): nothing is loaded or warmed. */
    Hold,
    /** Unlocked, or joining a conversation that runs: the app's model loads and the call session warms. */
    Warm,
    /** Warm, and a fresh show starts the conversation. */
    WarmAndTalk,
    /** Locked, a fresh show: the conversation starts at once, as at any unlocked phone, but no session is warmed ahead (it would carry the owner's memory). */
    TalkLocked,
}

internal fun firstFrame(locked: Boolean, callActive: Boolean, talks: Boolean): FirstFrame = when {
    locked && !callActive -> if (talks) FirstFrame.TalkLocked else FirstFrame.Hold
    talks -> FirstFrame.WarmAndTalk
    else -> FirstFrame.Warm
}

/** A suggestion above the pill. Talking live is the orb in the pill, so it has no chip of its own. */
internal sealed interface AssistChip {
    /** Ask about what is on screen; only when Android gave the overlay a screenshot. */
    data object AboutScreen : AssistChip
    data class Continue(val title: String, val sessionId: String, val profile: String) : AssistChip
    /** Something in the assistant's chat waits for the owner. It never says what, so it may show locked. */
    data class Waiting(val approval: Boolean) : AssistChip
}

/**
 * The chips in the order they appear. What waits for the owner comes first, because it matters most; the last chat's title is
 * history, so the lock screen never shows it; a screenshot is only ever granted unlocked, and the rule holds even if one came.
 */
internal fun assistChips(screenshot: Boolean, locked: Boolean, last: AssistChip.Continue?, waiting: AssistChip.Waiting?): List<AssistChip> = buildList {
    waiting?.let(::add)
    if (screenshot && !locked) add(AssistChip.AboutScreen)
    if (!locked && last != null && last.title.isNotBlank()) add(last)
}

/**
 * The chips that fit one line of [room] px at rest, each with the width it may take, so none is ever cut at the edge. What waits
 * always shows. The screen chip shows when it fits whole (the pill's + attaches the screen too). Continue shrinks into what is
 * left, its title ellipsized, down to [continueMin]; below that it is left out. [width] is a chip's own width; [gap] sits between.
 */
internal fun fitChips(chips: List<AssistChip>, room: Int, gap: Int, continueMin: Int, width: (AssistChip) -> Int): List<Pair<AssistChip, Int>> {
    val kept = mutableListOf<Pair<AssistChip, Int>>()
    var used = 0
    for (chip in chips) {
        val before = if (kept.isEmpty()) 0 else gap
        val left = room - used - before
        val own = width(chip)
        val given = when {
            own <= left -> own
            chip is AssistChip.Waiting -> left.coerceAtLeast(0)
            chip is AssistChip.Continue && left >= continueMin -> left
            else -> null
        } ?: continue
        kept += chip to given
        used += before + given
    }
    return kept
}

// --- one short line instead of a silent failure ---

/** The one thing a line offers to do about it, if anything. */
internal enum class LineAction { Allow, Open, SignIn, VoiceSettings, TryAgain, CallAgain, OpenWaiting, Unlock }

/** An expired sign-in or a provider that [refused] can't be fixed by calling again: the action opens Beacon (unlocked first) where the fix is. */
internal fun lineAction(line: OverlayLine, reason: CallReason? = null, refused: Boolean = false): LineAction? = when (line) {
    OverlayLine.Microphone -> LineAction.Allow
    OverlayLine.VoiceKey, OverlayLine.SignIn, OverlayLine.Queued -> LineAction.Open
    OverlayLine.NotSent -> LineAction.TryAgain
    OverlayLine.CallFailed -> if (refused) LineAction.VoiceSettings else if (reason == CallReason.SignInExpired) LineAction.SignIn else LineAction.CallAgain
    OverlayLine.Waiting -> LineAction.OpenWaiting
    // Asks Android for the unlock again; the overlay stays, and the unlock brings it back as a fresh start.
    OverlayLine.Unlock -> LineAction.Unlock
    OverlayLine.NotHeard, OverlayLine.NoRecognizer -> null
}

/** S1d (R3 #5, R4 #1): the assistant chat's box holds this question and sends it by itself (offline, not a refused file), so the overlay must not hand it back too. A settled Not sent copy goes only on the owner's Send, so it falls back to Try again. */
internal fun queuedInBox(queued: List<QueuedMessage>, question: String): Boolean =
    queued.any { it.text == question && it.state == "queued" && !it.fileNotSent() }

/** After a send failed the question goes back in the field, before what the owner typed there since: Try again sends the field. */
internal fun draftAfterNotSent(draft: String, question: String): String = if (draft.isBlank() || draft.trim() == question.trim()) question else question + "\n" + draft

/** When a question that seemed lost is answered after all, the copy put back in the field goes, unless the owner changed it. Words of its own lines stay. */
internal fun draftAfterLateAnswer(draft: String, question: String): String = if (draft.trim() == question.trim()) "" else draft.removePrefix(question + "\n")

// --- the reply, read from the assistant chat the question went to ---

/** The reply to the question asked when the chat held [before] message ids, while [sessionId] is still the open chat. */
internal data class AnswerProgress(val answer: String, val streaming: Boolean, val accepted: Boolean)

internal fun answerFrom(chat: ChatState, before: Set<String>, sessionId: String): AnswerProgress? {
    if (sessionId.isBlank() || chat.sessionId != sessionId) return null
    val fresh = dev.hermes.android.foldRepeatedFinal(chat.messages).filter { it.id !in before }
    val replies = fresh.filter { it.role == "assistant" && it.completion == null && !it.automatic }
    val live = chat.streamId.isNotBlank()
    val unsaved = unsavedAnswerWords(chat, before, fresh, live)
    // Hermes' own failure note closes a cut turn: the words said before it sit above it, where they were said.
    val noteAt = replies.indexOfFirst { it.displayKind == "failed_turn" }.let { if (it < 0) replies.size else it }
    val text = (replies.take(noteAt).map { it.text.trim() } + unsaved.kept + replies.drop(noteAt).map { it.text.trim() } + unsaved.live).filter { it.isNotEmpty() }.joinToString("\n\n")
    // Accepted once Hermes holds the question: its own message came back, a reply streams, or the send is still settling.
    val accepted = live || fresh.any { it.role == "user" } || replies.isNotEmpty() || chat.uncertain.isNotBlank()
    val streaming = live || chat.uncertain.isNotBlank() || replies.isEmpty()
    return AnswerProgress(text, streaming, accepted)
}

/** The words of this question's reply that Hermes' saved rows do not hold: the replies a cut kept, then the closed live segments and the live words. */
internal data class UnsavedAnswerWords(val kept: List<String>, val live: List<String>)

/**
 * The same words the chat draws for the turn, retired by the same rules: a kept copy of the turn's n-th segment goes once Hermes holds n of them, and a sealed segment goes by its place
 * in the turn (keptRowsNotSaved and sealedNotSaved, run whenever history arrives); only a copy with no place is told by its words. A kept copy that was already there when the
 * question was asked ([before] holds its id) belongs to an earlier turn of this chat and stays out.
 */
internal fun unsavedAnswerWords(chat: ChatState, before: Set<String>, fresh: List<dev.hermes.android.Message>, live: Boolean): UnsavedAnswerWords {
    val saved = fresh.filter { it.role == "assistant" && it.completion == null && !it.automatic && it.displayKind != "unconfirmed_reply" }.map { dev.hermes.android.sameWords(it.text) }.toSet()
    val kept = chat.raw.rows(dev.hermes.android.UNCONFIRMED_REPLIES).filter { row ->
        val words = row.optString("text").trim()
        row.optString("id") !in before && words.isNotEmpty() && !words.startsWith("Operation interrupted") &&
            (row.optString("id").startsWith(dev.hermes.android.KEPT_IN_TURN) || dev.hermes.android.sameWords(words) !in saved)
    }.sortedBy { it.optInt("_segment").takeIf { place -> place > 0 } ?: Int.MAX_VALUE }.map { it.optString("text").trim() }
    val sealed = if (live) chat.liveSealed.map { it.trim() } + listOf(chat.liveText.trim()) else emptyList()
    return UnsavedAnswerWords(kept, sealed.filter { it.isNotEmpty() })
}

/** The longest chat title a chip shows before an ellipsis. */
internal const val CHIP_TITLE_MAX = 24

/** [title] cut to [CHIP_TITLE_MAX] characters with an ellipsis when longer; never half of a two-part character such as an emoji. */
internal fun chipTitle(title: String): String {
    if (title.length <= CHIP_TITLE_MAX) return title
    val cut = title.take(CHIP_TITLE_MAX).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
    return cut.trimEnd() + "…"
}

/** The newest conversation that is not the assistant's own: the Continue chip. */
internal fun lastChat(rows: List<org.json.JSONObject>, assistantSession: String, profile: String): AssistChip.Continue? = rows.asSequence()
    .filterNot { row -> dev.hermes.android.ui.rowIsChat(row, assistantSession) } // also the assistant's chat listed under a newer session id
    .map { row -> Triple(dev.hermes.android.core.sessionRowId(row), row.optString("title").trim(), row.optString("profile").ifBlank { profile }) }
    .firstOrNull { (id, title, _) -> id.isNotBlank() && title.isNotBlank() }
    ?.let { (id, title, rowProfile) -> AssistChip.Continue(chipTitle(title), id, rowProfile) }

// --- the ground under the overlay ---

/** The solid ground starts this far (dp) above the topmost surface: the chips, the card or the line. */
internal const val GROUND_LEAD_DP = 24

/** How much of the theme's background lies under the surfaces: all of it in light and .98 in dark, so no app shows between them. */
internal fun groundAlpha(dark: Boolean): Float = if (dark) .98f else 1f

// --- the live conversation ---

/** What starting the conversation does now: join one that runs, ask for what is missing first, or start. */
internal enum class LiveStart { Join, SignIn, Microphone, Start }

/** A conversation that runs is joined; otherwise being signed in (or still restoring) and the microphone come before a start, so no start is a dead end. */
internal fun liveStart(callActive: Boolean, signedIn: Boolean, micGranted: Boolean): LiveStart = when {
    callActive -> LiveStart.Join
    !signedIn -> LiveStart.SignIn
    !micGranted -> LiveStart.Microphone
    else -> LiveStart.Start
}

/** Whether a show starts the conversation by itself once its first frame is drawn: every fresh one. A re-show (an unlock bringing the same answer back) keeps what was on screen. */
internal fun talksOnShow(reshow: Boolean): Boolean = !reshow

/**
 * One live caption: [owner] says whose words, the owner's or the assistant's; [isFinal] gates the owner's live region; [id] is the
 * row's stable identity, so a line keeps its Compose node when an older one leaves.
 */
internal data class Caption(val owner: Boolean, val text: String, val isFinal: Boolean = true, val id: String = text)

/** Only the owner's final words are announced; an assistant reply or an owner line still being heard stays quiet. */
internal fun captionAnnounces(caption: Caption): Boolean = caption.owner && caption.isFinal

/** The call's newest two visible transcript rows above the text box. */
internal fun liveCaptions(transcripts: List<CallTranscript>): List<Caption> =
    transcripts.filter { it.text.isNotBlank() }.takeLast(2).map { Caption(it.role == "user", it.text.trim(), it.final, it.eventId) }

/** What the orb in the text box shows: a tap to talk, then the conversation's own state; a tap on it while live ends the conversation. */
internal enum class OrbFace { Talk, Connecting, Listening, Speaking, Working }

internal fun orbFace(live: Boolean, call: CallState): OrbFace = when {
    !live -> OrbFace.Talk
    !call.active -> OrbFace.Connecting
    else -> when (presenceState(call)) {
        SphereState.Thinking -> OrbFace.Working
        SphereState.Speaking, SphereState.Streaming -> OrbFace.Speaking
        else -> if (call.linkPending) OrbFace.Connecting else OrbFace.Listening
    }
}

/**
 * The approval the live conversation waits on, when it belongs to the account the overlay is signed in to: the same rule the app's own
 * screen uses before it asks. Null for none, another account's, or a call that is not running.
 */
internal fun waitingApproval(call: CallState, authenticated: Boolean, origin: String, owner: String, profile: String): CallToolApproval? =
    call.toolApprovals.firstOrNull()?.takeIf {
        authenticated && call.active && call.conversationScope?.let { s -> s.owner == owner && s.profile == profile && s.origin == origin } == true
    }

/** How the overlay shows [waitingApproval]: the whole card, or locked only that something waits (no details) with a way to say no. */
internal enum class ApprovalShow { None, Card, Locked }

internal fun approvalShow(live: Boolean, approval: CallToolApproval?, locked: Boolean): ApprovalShow = when {
    !live || approval == null -> ApprovalShow.None
    locked -> ApprovalShow.Locked
    else -> ApprovalShow.Card
}
