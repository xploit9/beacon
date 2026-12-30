package dev.hermes.android.voice

import dev.hermes.android.assist.Caption
import dev.hermes.android.assist.captionAnnounces as overlayAnnounces
import dev.hermes.android.ui.captionAnnounces as lineAnnounces
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 284 and review finding 13: only the owner's final caption is a live region on every caption surface. */
class CaptionLiveRegionTest {
    @Test fun onlyTheOwnersFinalCaptionIsALiveRegion() {
        assertTrue(lineAnnounces(CallTranscript("call-284:user:1", "user", "Call Sam", final = true)))
        assertFalse(lineAnnounces(CallTranscript("call-284:assistant:1", "assistant", "Calling Sam", final = true)))
        assertFalse(lineAnnounces(CallTranscript("call-284:user:2", "user", "Call", final = false)))
        assertTrue(overlayAnnounces(Caption(true, "Call Sam")))
        assertFalse(overlayAnnounces(Caption(false, "Calling Sam")))
        assertFalse(overlayAnnounces(Caption(true, "Call", isFinal = false)))
    }
}
