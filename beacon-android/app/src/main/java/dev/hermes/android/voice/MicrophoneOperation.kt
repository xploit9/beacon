package dev.hermes.android.voice

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class MicrophoneIntent(val generation: Long, val muted: Boolean, val held: Boolean) {
    val enabled get() = !muted && !held
}
/**
 * A call that rings or runs in any app, as far as Android names one without a permission: its sound [mode], a ringtone among what is [playing] (usage, content), a call's
 * sound beside this talk's player, there once [own] is (he may be muted), or a call microphone among the [recorders] (source, session) that is not its [own].
 * While a talk runs, a phone call that rings is not named.
 */
internal fun callUp(mode: Int, playing: List<Pair<Int, Int>>, recorders: List<Pair<Int, Int>>, own: Int?): Boolean =
    mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_RINGTONE || playing.any { (usage) -> usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE } ||
        // During a talk Android plays a notification's beep as call sound too: only its content tells them apart.
        playing.count { (usage, content) -> usage == AudioAttributes.USAGE_VOICE_COMMUNICATION && content != AudioAttributes.CONTENT_TYPE_SONIFICATION } > (if (own == null) 0 else 1) ||
        recorders.any { (source, session) -> source == MediaRecorder.AudioSource.VOICE_COMMUNICATION && session != own }
/**
 * A talk beside the phone's other calls, looked at once a second. It is held as a call appears; so one that he took up beside a call stays up. Once no call is
 * left ([over]) it goes on by itself on the unlocked phone, and with his press on the locked one. Android names no phone call that rings, so not in the first
 * minute of a hold; nor an app's call between its ringtone and its microphone, so only after [QUIET] looks. Ten minutes end it: some voices cost by the minute.
 */
internal class TalkBesideCalls(callUp: Boolean) {
    enum class Next { Wait, Hold, TakeUp, End }
    @Volatile private var clear = if (callUp) 0 else LOOKS
    /** A call ran a moment ago. */
    val running get() = clear < LOOKS
    /** Android has named no call for some seconds, and the first minute has passed. */
    @Volatile var over = false
        private set
    fun look(callUp: Boolean, heldSince: Long?, now: Long, locked: () -> Boolean): Next {
        val appears = callUp && clear >= LOOKS
        clear = if (callUp) 0 else clear + 1
        over = heldSince != null && clear >= QUIET && now - heldSince >= FIRST_MILLIS
        return when {
            heldSince == null -> if (appears) Next.Hold else Next.Wait
            now - heldSince >= LIMIT_MILLIS -> Next.End
            over && !locked() -> Next.TakeUp
            else -> Next.Wait
        }
    }
    /** [LOOKS]: between two calls the phone can name none for a moment. */
    companion object { const val LOOKS = 2; const val QUIET = 10; const val FIRST_MILLIS = 60_000L; const val LIMIT_MILLIS = 10 * 60_000L }
}
/**
 * Whether Android itself has put the talk on hold, for a call he answered or dialled. Beacon's own hold is not told to Android: said while a phone call rings, it
 * takes the sound mode to "phone call", and one he misses leaves it there. And Android 14 refuses to make a talk active that already is, so only its own hold is lifted.
 */
internal class AndroidHold {
    @Volatile var on = false
    private val asking = Mutex()
    /** Whether the talk may go on. Not if Android refuses, or has put it on hold again meanwhile. Asked twice at once, the second waits for Android's answer to the first. */
    suspend fun lift(setActive: suspend () -> Boolean): Boolean = asking.withLock {
        if (on) { on = false; if (!setActive()) on = true }
        !on
    }
}
/**
 * What Android says of the call's microphone, a headset's mute button say. Android knows nothing of Beacon's own Mute and says "not muted" again when a phone
 * call is answered. So only a change of its word counts, and none during a hold: he mutes his phone call there.
 */
internal class AndroidMute {
    private var last = false
    fun counts(muted: Boolean, held: Boolean): Boolean = (muted != last && !held).also { last = muted }
}
/**
 * Whether the Mute of his phone call goes on again as a talk ends. Android takes it off with the last call, so only while the talk is still a call [inAndroid] or his
 * phone call runs, by the sound [mode]; set with no call left, it would leave the microphone off for every app.
 */
internal fun muteCanGoBack(inAndroid: Boolean, mode: Int): Boolean = inAndroid || mode == AudioManager.MODE_IN_CALL
internal class MicrophoneIntentGate {
    private var intent = MicrophoneIntent(0,false,false)
    @Synchronized fun request(muted: Boolean? = null, held: Boolean? = null): MicrophoneIntent {
        intent = MicrophoneIntent(intent.generation+1,muted ?: intent.muted,held ?: intent.held)
        return intent
    }
    @Synchronized fun snapshot() = intent
    @Synchronized fun current(expected: MicrophoneIntent) = intent === expected
}
