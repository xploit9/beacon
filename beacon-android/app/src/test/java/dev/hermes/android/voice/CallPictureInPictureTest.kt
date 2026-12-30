package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallPictureInPictureTest {
    private fun call(active: Boolean, state: String, muted: Boolean = false, callId: String = "call-1") =
        CallState(active = active, state = state, muted = muted, callId = callId)

    @Test fun theCallOwnsTheSmallWindowUntilItCloses() {
        val live = call(active = true, state = "listening")
        assertTrue(live.showCallInPip(true))
        assertTrue(live.copy(held = true, muted = true).showCallInPip(true))
        assertTrue(call(active = false, state = "ending").showCallInPip(true))
        assertFalse(live.showCallInPip(false))
        assertFalse(CallState().showCallInPip(true))
        assertTrue(CallState().showCallInPip(true, lockChosen = true))
        assertFalse(CallState().showCallInPip(false, lockChosen = true))
    }

    @Test fun aLiveCallWithoutAnIdDoesNotAutoEnterOrOfferActions() {
        val pending = callPictureInPicture(call(active = true, state = "connecting", callId = ""))
        assertFalse(pending.autoEnter)
        assertTrue(pending.actions.isEmpty())
    }

    @Test fun autoEnterTurnsOnOnlyWhileACallIsLive() {
        for (state in listOf("connecting", "reconnecting", "listening", "thinking", "speaking")) {
            assertTrue(state, callPictureInPicture(call(active = true, state = state)).autoEnter)
        }
        assertFalse(callPictureInPicture(call(active = false, state = "idle")).autoEnter)
        assertFalse(callPictureInPicture(call(active = false, state = "ending")).autoEnter)
        assertFalse(callPictureInPicture(call(active = true, state = "ending")).autoEnter)
    }

    @Test fun liveCallOffersMuteAndEndWithMatchingServiceIntents() {
        val params = callPictureInPicture(call(active = true, state = "listening"))
        assertEquals(listOf(CallPipActionKind.Mute, CallPipActionKind.End), params.actions.map { it.kind })

        val mute = params.actions[0]
        assertEquals("Mute", mute.label)
        assertEquals(BeaconCallService.MUTE, mute.intent.action)
        assertEquals("call-1", mute.intent.callId)
        assertEquals(22, mute.intent.requestCode)

        val end = params.actions[1]
        assertEquals("End call", end.label)
        assertEquals(BeaconCallService.HANGUP, end.intent.action)
        assertEquals("call-1", end.intent.callId)
        assertEquals(23, end.intent.requestCode)
    }

    @Test fun aHeldCallOffersResumeInMutesPlace() {
        val place = callPictureInPicture(call(active = true, state = "listening", muted = true).copy(held = true)).actions.first()
        assertEquals("Resume", place.label)
        assertEquals("Its own word: pressed as the hold ends it mutes nothing", BeaconCallService.RESUME, place.intent.action)
    }

    @Test fun mutedLiveCallOffersUnmuteAndIdleCallOffersNoActions() {
        val muted = callPictureInPicture(call(active = true, state = "speaking", muted = true))
        assertEquals("Unmute", muted.actions.first { it.kind == CallPipActionKind.Mute }.label)
        assertTrue(muted.autoEnter)

        val idle = callPictureInPicture(call(active = false, state = "idle"))
        assertTrue(idle.actions.isEmpty())
        val ending = callPictureInPicture(call(active = false, state = "ending"))
        assertTrue(ending.actions.isEmpty())
    }
}
