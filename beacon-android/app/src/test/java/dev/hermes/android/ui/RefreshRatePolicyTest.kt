package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RefreshRatePolicyTest {
    @Test fun onlyIdleEmptyChatCapsTheRefreshRate() {
        assertTrue(shouldCapIdleEmptyChat(empty = true, callActive = false, working = false))
        assertFalse(shouldCapIdleEmptyChat(empty = false, callActive = false, working = false))
        assertFalse(shouldCapIdleEmptyChat(empty = true, callActive = true, working = false))
        assertFalse(shouldCapIdleEmptyChat(empty = true, callActive = false, working = true))
    }

    @Test fun onlyTheVisibleIdleSphereQualifies() {
        fun shown(
            beaconOpening: Boolean = false,
            beaconUnavailable: Boolean = false,
            sessionBlank: Boolean = false,
            beaconOff: Boolean = false,
            transcriptShown: Boolean = true,
            hasMessages: Boolean = false,
            streaming: Boolean = false,
            sending: Boolean = false,
            saved: Boolean = false,
        ) = idleEmptyChatSphereShown(beaconOpening, beaconUnavailable, sessionBlank, beaconOff,
            transcriptShown, hasMessages, streaming, sending, saved)

        assertTrue("a ready, empty new chat shows the idle sphere", shown(sessionBlank = true, transcriptShown = false))
        assertTrue("ready empty chat transcript shows the idle sphere", shown())
        assertFalse("an opening Beacon skeleton is work", shown(sessionBlank = true, transcriptShown = false, beaconOpening = true))
        assertFalse("a Beacon unavailable page is not the idle sphere", shown(sessionBlank = true, transcriptShown = false, beaconUnavailable = true))
        assertFalse("a named chat loading its transcript shows a skeleton", shown(transcriptShown = false))
        assertFalse("a saved empty transcript shows no sphere", shown(saved = true))
        assertFalse(shown(hasMessages = true))
        assertFalse(shown(streaming = true))
        assertFalse(shown(sending = true))
        assertFalse("The first send already belongs to the transcript", shown(sessionBlank = true, sending = true))
        assertTrue("a Beacon-off chat has the sphere", shown(beaconOff = true, saved = true))
    }

    @Test fun capChoosesTheBestSupportedRateAtOrBelowSixty() {
        assertEquals(60f, idleEmptyChatRefreshRate(120f, listOf(60f, 90f, 120f))!!, 0.01f)
        assertEquals(59.94f, idleEmptyChatRefreshRate(120f, listOf(59.94f, 90f, 120f))!!, 0.01f)
        assertEquals(60f, idleEmptyChatRefreshRate(60f, listOf(60f, 120f))!!, 0.01f)
        assertNull(idleEmptyChatRefreshRate(120f, listOf(90f, 120f)))
        assertNull(idleEmptyChatRefreshRate(0f, listOf(60f, 120f)))
    }

    @Test fun voteReplacesTheWindowPreferenceAndRestorePutsItBack() {
        val window = FakeRefreshRateWindow(RefreshRatePreference(0f, 7))
        val vote = RefreshRateVote(window)
        vote.cap(60f)
        assertEquals(60f, window.value.preferredRefreshRate, 0.01f)
        assertEquals(0, window.value.preferredDisplayModeId)
        vote.cap(50f)
        assertEquals("a second cap keeps the original snapshot", 60f, window.value.preferredRefreshRate, 0.01f)
        vote.restore()
        assertEquals(RefreshRatePreference(0f, 7), window.value)
        vote.restore()
        assertEquals(RefreshRatePreference(0f, 7), window.value)
    }

    private class FakeRefreshRateWindow(var value: RefreshRatePreference) : RefreshRateWindow {
        override fun read(): RefreshRatePreference = value
        override fun write(preference: RefreshRatePreference) { value = preference }
    }
}
