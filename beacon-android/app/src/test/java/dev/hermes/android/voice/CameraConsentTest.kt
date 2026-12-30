package dev.hermes.android.voice

import org.junit.Assert.*
import org.junit.Test

class CameraConsentTest {
    @Test fun cameraRequiresExplicitConsentAndVisibleLiveUnheldCall() {
        assertTrue(cameraMayShare(true, true, false, false))
        assertFalse(cameraMayShare(false, true, false, false))
        assertFalse(cameraMayShare(true, false, false, false))
        assertFalse(cameraMayShare(true, true, true, false))
        assertFalse(cameraMayShare(true, true, false, true))
    }
    @Test fun returningFromBackgroundOrHoldDoesNotRestoreWithdrawnConsent() {
        val withdrawn = cameraMayShare(true, false, false, false)
        assertFalse(cameraMayShare(withdrawn, true, false, false))
        val held = cameraMayShare(true, true, true, false)
        assertFalse(cameraMayShare(held, true, false, false))
    }
}
