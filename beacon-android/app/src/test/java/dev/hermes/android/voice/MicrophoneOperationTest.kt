package dev.hermes.android.voice

import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import dev.hermes.android.voice.TalkBesideCalls.Next
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class MicrophoneOperationTest {
    /** One look in each of the [seconds], all of them with the same answer. The lock is asked only for a held talk that may go on: that is a call into Android. */
    private fun TalkBesideCalls.answers(next: Next, seconds: IntRange, callUp: Boolean = false, heldSince: Long? = 0L, locked: Boolean = false, over: Boolean = next == Next.TakeUp) =
        seconds.forEach { assertEquals("$it", next, look(callUp, heldSince, it * 1_000L) { check(this.over); locked }); if (next != Next.End) assertEquals("His press, $it", over, this.over) }

    /** Row 497: after his phone call the talk stayed on hold for good. */
    @Test fun onTheUnlockedPhoneATalkGoesOnAfterTheCall() {
        val talk = TalkBesideCalls(callUp = false)
        talk.answers(Next.Wait, 1..5, heldSince = null)
        talk.answers(Next.Hold, 6..6, callUp = true, heldSince = null)
        talk.answers(Next.Wait, 7..300, callUp = true, heldSince = 6_000L)
        talk.answers(Next.Wait, 301..301, heldSince = 6_000L)
        assertTrue("One look without it", talk.running)
        talk.answers(Next.Wait, 302..302, callUp = true, heldSince = 6_000L)
        // One look can fall between two calls. Android can refuse while it still clears the call away: asked again.
        talk.answers(Next.Wait, 303..311, heldSince = 6_000L)
        assertFalse(talk.running)
        talk.answers(Next.TakeUp, 312..318, heldSince = 6_000L)
    }
    /**
     * The locked phone rings, and Beacon alone holds the talk. After a call he missed or refused Android said "phone call" for good, and neither the unlock nor
     * his press took the talk up. Nor does Android hold it: asked to make it active, Android 14 refuses.
     */
    @Test fun aCallHeMissedOrRefusedLetsTheTalkGoOnWithoutAWordToAndroid() = runBlocking {
        val talk = TalkBesideCalls(callUp = false)
        talk.answers(Next.Wait, 1..59, locked = true)
        talk.answers(Next.Wait, 60..400, locked = true, over = true)
        talk.answers(Next.TakeUp, 401..401)
        val android = AndroidHold()
        assertTrue(android.lift { error("Android holds nothing") })
    }
    /** He answers: Android holds the talk too. After the phone call the unlock or his press takes it up, and Android is asked once. */
    @Test fun aCallHeAnsweredLetsTheTalkGoOnOnceItIsOver() = runBlocking {
        val talk = TalkBesideCalls(callUp = false)
        val android = AndroidHold()
        talk.answers(Next.Wait, 1..20, locked = true)
        android.on = true
        talk.answers(Next.Wait, 21..200, callUp = true, locked = true)
        talk.answers(Next.Wait, 201..209, locked = true)
        talk.answers(Next.Wait, 210..300, locked = true, over = true)
        talk.answers(Next.TakeUp, 301..301)
        var asked = 0
        assertFalse("Android refuses", android.lift { asked++; false })
        assertFalse("The next call is answered at that moment", android.lift { asked++; android.on = true; true })
        assertTrue(android.lift { asked++; true })
        assertTrue("Not once more", android.lift { asked++; true })
        assertEquals(3, asked)
    }
    /** He presses Resume twice during his phone call, and Android refuses: the second press took the first one's question for a yes, and the microphone opened. */
    @Test fun twoPressesOnResumeWaitForTheSameAnswer() = runBlocking {
        val android = AndroidHold().apply { on = true }
        val answer = CompletableDeferred<Boolean>()
        val presses = List(2) { async { android.lift { answer.await() } } }
        yield()
        answer.complete(false)
        assertEquals(listOf(false, false), presses.awaitAll())
        assertTrue("Android still holds it", android.on)
    }
    /** The line that Android refused Resume goes with the hold. What he has not read yet stays. */
    @Test fun aHoldLeavesTheOtherLinesOfTheCall() {
        assertEquals("", CallState(error = CALL_NOT_RESUMED).withoutResumeLine().error)
        for (line in listOf(CALL_LOST_HERMES, "Camera stopped.", "")) assertEquals(line, CallState(error = line).withoutResumeLine().error)
    }
    /** He answers another app's call, which needs some seconds from its ringtone to its microphone: Beacon went on in between, and Android put his new call on hold. */
    @Test fun betweenTheRingtoneAndTheMicrophoneOfAnAppsCallTheTalkWaits() {
        for (answered in listOf(13, 130)) {
            val talk = TalkBesideCalls(callUp = false)
            talk.answers(Next.Wait, 1..5, heldSince = null)
            talk.answers(Next.Hold, 6..6, callUp = true, heldSince = null)
            talk.answers(Next.Wait, 7 until answered, callUp = true, heldSince = 6_000L)
            talk.answers(Next.Wait, answered..answered + 7, heldSince = 6_000L)
            talk.answers(Next.Wait, answered + 8..300, callUp = true, heldSince = 6_000L)
            // The next one in the same hold.
            talk.answers(Next.Wait, 301..308, heldSince = 6_000L)
            talk.answers(Next.Wait, 309..400, callUp = true, heldSince = 6_000L)
            talk.answers(Next.Wait, 401..409, heldSince = 6_000L)
            talk.answers(Next.TakeUp, 410..410, heldSince = 6_000L)
        }
    }
    /** He unlocks while it still rings, and Android names no call: the microphone opened under the ringing call after two seconds. */
    @Test fun aHoldLastsAMinute() {
        val talk = TalkBesideCalls(callUp = false)
        talk.answers(Next.Wait, 1..3, locked = true)
        talk.answers(Next.Wait, 4..59)
        talk.answers(Next.TakeUp, 60..60)
        talk.answers(Next.Wait, 61..61, heldSince = null)
        talk.answers(Next.Wait, 62..63, heldSince = 62_000L)
    }
    /** Some voices cost by the minute, and a held talk makes the locked phone's next call ring as a second one. */
    @Test fun tenMinutesEndAHoldWhateverRuns() {
        for (locked in listOf(true, false)) {
            val talk = TalkBesideCalls(callUp = false)
            talk.answers(Next.Wait, 1..599, callUp = true, locked = locked)
            talk.answers(Next.End, 600..600, callUp = true, locked = locked)
        }
        val missed = TalkBesideCalls(callUp = false)
        missed.answers(Next.Wait, 1..59, locked = true)
        missed.answers(Next.Wait, 60..599, locked = true, over = true)
        missed.answers(Next.End, 600..600, locked = true)
        val again = TalkBesideCalls(callUp = false)
        again.answers(Next.Wait, 1..500, callUp = true)
        again.answers(Next.Wait, 501..510, heldSince = null)
        again.answers(Next.Wait, 511..569, heldSince = 510_000L)
        again.answers(Next.TakeUp, 570..570, heldSince = 510_000L)
        again.answers(Next.Wait, 571..1_109, heldSince = 510_000L, locked = true, over = true)
        again.answers(Next.End, 1_110..1_110, heldSince = 510_000L, locked = true)
    }
    /** A game's voice room that was there before the talk, and his own Resume beside a call: only a call that appears holds it. */
    @Test fun aCallThatIsThereAlreadyHoldsNothing() {
        val talk = TalkBesideCalls(callUp = true)
        // One look can fall between the talk's own session and its player.
        for (look in 1..60) talk.answers(Next.Wait, look..look, callUp = look != 2, heldSince = null)
        talk.answers(Next.Wait, 61..62, heldSince = null)
        talk.answers(Next.Hold, 63..63, callUp = true, heldSince = null)
        talk.answers(Next.Wait, 64..70, callUp = true, heldSince = 63_000L)
        talk.answers(Next.Wait, 71..90, callUp = true, heldSince = null)
    }
    /** He unlocked during another app's call, whose sound mode is Beacon's own, and Beacon took the call away from him. */
    @Test fun anotherAppsCallMicrophoneIsACallAndBeaconsOwnIsNot() {
        fun recorders(vararg all: Pair<Int, Int>, own: Int? = 7) = callUp(AudioManager.MODE_IN_COMMUNICATION, emptyList(), all.toList(), own)
        val call = MediaRecorder.AudioSource.VOICE_COMMUNICATION
        assertFalse("The talk's own recorder runs through the hold", recorders(call to 7))
        assertTrue(recorders(call to 7, call to 9))
        assertTrue("Before the talk has a recorder", recorders(call to 9, own = null))
        assertFalse("Dictation, a voice note, the assistant's own word", recorders(call to 7, MediaRecorder.AudioSource.VOICE_RECOGNITION to 9, MediaRecorder.AudioSource.MIC to 10, 1999 to 11))
    }
    @Test fun aPhoneCallAndARingtoneAreCallsToo() {
        fun sound(mode: Int, vararg playing: Int, own: Int? = 7) = callUp(mode, playing.map { it to AudioAttributes.CONTENT_TYPE_UNKNOWN }, emptyList(), own)
        assertTrue(sound(AudioManager.MODE_IN_CALL))
        assertTrue(sound(AudioManager.MODE_RINGTONE))
        assertTrue(sound(AudioManager.MODE_IN_COMMUNICATION, AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_NOTIFICATION_RINGTONE))
        assertFalse("The talk itself, music and an alarm", sound(AudioManager.MODE_IN_COMMUNICATION, AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_ALARM))
        assertTrue("Muted in a meeting whose app closes its microphone then", sound(AudioManager.MODE_IN_COMMUNICATION, AudioAttributes.USAGE_VOICE_COMMUNICATION, AudioAttributes.USAGE_VOICE_COMMUNICATION))
        assertTrue("The same before the talk has a player: the meeting was there first", sound(AudioManager.MODE_IN_COMMUNICATION, AudioAttributes.USAGE_VOICE_COMMUNICATION, own = null))
        assertFalse(sound(AudioManager.MODE_NORMAL))
    }
    /** Row 497: a message that came during a talk put the talk on hold. Android plays a notification's beep as call sound then: usage=USAGE_VOICE_COMMUNICATION content=CONTENT_TYPE_SONIFICATION. */
    @Test fun aNotificationsBeepDuringATalkIsNoCall() {
        fun sound(vararg playing: Pair<Int, Int>, own: Int? = 7) = callUp(AudioManager.MODE_IN_COMMUNICATION, playing.toList(), emptyList(), own)
        val talk = AudioAttributes.USAGE_VOICE_COMMUNICATION to AudioAttributes.CONTENT_TYPE_SPEECH
        val beep = AudioAttributes.USAGE_VOICE_COMMUNICATION to AudioAttributes.CONTENT_TYPE_SONIFICATION
        assertFalse("Beside the talk", sound(talk, beep))
        assertFalse("Before the talk has a player", sound(beep, own = null))
        assertTrue("Another call's sound", sound(talk, talk))
        assertTrue("One that does not say what it is", sound(talk, AudioAttributes.USAGE_VOICE_COMMUNICATION to AudioAttributes.CONTENT_TYPE_UNKNOWN))
        assertTrue("A beep during another call", sound(talk, beep, talk))
        assertTrue("A call that rings", sound(talk, AudioAttributes.USAGE_NOTIFICATION_RINGTONE to AudioAttributes.CONTENT_TYPE_SONIFICATION))
    }

    /** Row 497: muted in the talk, then he answers a phone call. Android's "not muted" of that moment opened the microphone once the talk went on. */
    @Test fun anAnsweredPhoneCallDoesNotUnmuteTheTalk() {
        val android = AndroidMute()
        assertFalse("Android's word at the start is no change", android.counts(false, held = false))
        assertFalse("At the answer", android.counts(false, held = true))
        assertFalse("Once the talk goes on", android.counts(false, held = false))
        assertTrue("The headset's button mutes", android.counts(true, held = false))
        assertFalse("The answer does not undo it", android.counts(false, held = true))
        assertFalse(android.counts(false, held = false))
        assertFalse("He mutes his phone call", android.counts(true, held = true))
        assertFalse("And unmutes it: the talk came back muted", android.counts(false, held = true))
        assertFalse(android.counts(false, held = false))
        assertTrue(android.counts(true, held = false))
        assertTrue("The headset's button unmutes too", android.counts(false, held = false))
    }
    /** Row 497: his muted phone call ended while the talk beside it still connected. The talk's end put the Mute on again, with no call left to take it off. */
    @Test fun aTalkThatEndsWithNoCallLeftMutesNothing() {
        assertFalse("His phone call is over", muteCanGoBack(inAndroid = false, AudioManager.MODE_NORMAL))
        assertFalse("The talk's own sound mode is no phone call", muteCanGoBack(inAndroid = false, AudioManager.MODE_IN_COMMUNICATION))
        assertTrue("His phone call still runs: muted as he left it", muteCanGoBack(inAndroid = false, AudioManager.MODE_IN_CALL))
        assertTrue("The talk is a call: Android switches the microphone on after the last one", muteCanGoBack(inAndroid = true, AudioManager.MODE_IN_COMMUNICATION))
    }
    @Test fun newerMuteOrHoldIntentRejectsQueuedAudioFromPreviousIntent() {
        val gate = MicrophoneIntentGate()
        val initial = gate.snapshot()
        assertTrue(initial.enabled)
        val muted = gate.request(muted = true)
        assertFalse(gate.current(initial))
        assertFalse(muted.enabled)
        val held = gate.request(muted = false, held = true)
        assertFalse(gate.current(muted))
        assertFalse(held.enabled)
        val resumed = gate.request(held = false)
        assertFalse(gate.current(held))
        assertTrue(resumed.enabled)
        assertSame(resumed, gate.snapshot())
        assertTrue(gate.current(resumed))
    }
}
