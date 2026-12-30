package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallChipTest {
    @Test fun systemChipReflectsActualCallState() {
        val call=CallState(active=true,state="listening",startedAt=1_000L,liveAt=1_000L)
        // Android draws the running clock only while the chip has no text of its own.
        assertNull(call.chipText())
        assertNull(call.copy(remoteSpeaking=true).chipText())
        assertNull(call.copy(muted=true).chipText())
        assertEquals("Hold",call.copy(muted=true,held=true).chipText())
        assertEquals("Start",call.copy(state="connecting",startStages=0,liveAt=0).chipText())
        assertEquals("Ended",call.copy(active=false).chipText())
    }
}
