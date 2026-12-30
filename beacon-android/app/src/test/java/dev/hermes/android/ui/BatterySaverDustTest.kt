package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class BatterySaverDustTest {
    @Test fun batterySaverDropsToCalmAndMeasuresFewerActualSpecks() {
        assertEquals(MotionTier.Calm, motionTierFor(motionAllowed = true, batterySaver = true))
        assertEquals(MotionTier.Calm, motionTierFor(motionAllowed = true, screenReader = true))

        // Measured on the untouched base: DustCore seeds 10 specks. VoicePresence seeds 16,000 on a 360 x 520 dp call
        // area and 500 on a 48 x 48 dp bubble. On Battery Saver the same frame-time renderers seed exactly half.
        assertEquals(10, dustCoreSpecksFor(MotionTier.Full))
        assertEquals(5, dustCoreSpecksFor(MotionTier.Calm))
        assertEquals(16000, presenceParticleCount(360f, 520f, MotionTier.Full))
        assertEquals(8000, presenceParticleCount(360f, 520f, MotionTier.Calm))
        assertEquals(500, presenceParticleCount(48f, 48f, MotionTier.Full))
        assertEquals(250, presenceParticleCount(48f, 48f, MotionTier.Calm))
    }

    @Test fun stillMotionKeepsItsDustWhileCalmKeepsTheFrameClock() {
        assertEquals(10, dustCoreSpecksFor(MotionTier.Still))
        assertEquals(16000, presenceParticleCount(360f, 520f, MotionTier.Still))
        assertEquals(1f, presenceStir(0f))
        assertEquals(2.6f, presenceStir(1f), 1e-6f)
    }
}
