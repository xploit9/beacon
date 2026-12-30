package dev.hermes.android.agentphone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentPhonePictureInPictureTest {
    @Test fun watchViewAutoEntersOnlyWhileWatchingLiveAndSupported() {
        val live = agentPhonePipSpec(720, 1600, watching = true, live = true, finishing = false, pipSupported = true)
        assertTrue(live.autoEnter)

        assertFalse(agentPhonePipSpec(720, 1600, watching = false, live = true, finishing = false, pipSupported = true).autoEnter)
        assertFalse(agentPhonePipSpec(720, 1600, watching = true, live = false, finishing = false, pipSupported = true).autoEnter)
        assertFalse(agentPhonePipSpec(720, 1600, watching = true, live = true, finishing = true, pipSupported = true).autoEnter)
        assertFalse(agentPhonePipSpec(720, 1600, watching = true, live = true, finishing = false, pipSupported = false).autoEnter)
    }

    @Test fun watchViewAspectFollowsTheFrameInsideAndroidPiPBounds() {
        val portrait = agentPhonePipSpec(720, 1600, watching = true, live = true, finishing = false, pipSupported = true)
        assertEquals(450, portrait.aspectWidth)
        assertEquals(1000, portrait.aspectHeight)

        val tooWide = agentPhonePipSpec(2000, 400, watching = true, live = true, finishing = false, pipSupported = true)
        assertEquals(2390, tooWide.aspectWidth)
        assertEquals(1000, tooWide.aspectHeight)

        val tooTall = agentPhonePipSpec(400, 2000, watching = true, live = true, finishing = false, pipSupported = true)
        assertEquals(419, tooTall.aspectWidth)
        assertEquals(1000, tooTall.aspectHeight)
    }

    @Test fun watchViewUsesSquareFallbackUntilAFrameExists() {
        val empty = agentPhonePipSpec(0, 0, watching = true, live = true, finishing = false, pipSupported = true)
        assertEquals(1000, empty.aspectWidth)
        assertEquals(1000, empty.aspectHeight)
        assertTrue(empty.autoEnter)
    }
}
