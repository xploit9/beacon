package dev.hermes.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 179: an open chat with nothing running read its details every 5 s (720 times an hour) with no backoff. */
class IdleChatWatchBackoffTest {
    @Test fun anIdleOpenChatReadsAt5sForAMinuteThenEvery15Then30Then60() {
        var now = 0L
        val watch = IdleChatWatch(now = { now })
        val reads = mutableListOf<Long>()
        repeat(20) { now += watch.nextDelayMs(); reads += now }

        assertEquals(listOf(5_000L, 10_000L, 15_000L, 20_000L, 25_000L, 30_000L, 35_000L, 40_000L, 45_000L, 50_000L, 55_000L, 60_000L,
            75_000L, 105_000L, 165_000L, 225_000L, 285_000L, 345_000L, 405_000L, 465_000L), reads)
    }

    @Test fun aPendingSendAQueuedRowAnUnboundChatOrAStreamEventStartsTheMinuteOver() {
        assertFalse(idleChatWatchMoving(pendingSend = false, queuedRow = false, unbound = false, streamEvent = false))
        assertTrue(idleChatWatchMoving(pendingSend = true, queuedRow = false, unbound = false, streamEvent = false))
        assertTrue(idleChatWatchMoving(pendingSend = false, queuedRow = true, unbound = false, streamEvent = false))
        assertTrue(idleChatWatchMoving(pendingSend = false, queuedRow = false, unbound = true, streamEvent = false))
        assertTrue(idleChatWatchMoving(pendingSend = false, queuedRow = false, unbound = false, streamEvent = true))
    }

    @Test fun aChangeInsideTheLongWaitPutsTheNextReadBackAt5s() {
        var now = 0L
        val watch = IdleChatWatch(now = { now })
        now = 400_000L
        assertEquals("an hour idle by itself waits a minute", 60_000L, watch.nextDelayMs())

        watch.reset()

        assertEquals(5_000L, watch.nextDelayMs())
    }

    @Test fun aDeviceCaseKeepsItsOwnBaseSoTheWatchStillRunsFast() {
        // Several device cases shorten the watch to 150 ms; the backoff steps stay multiples of that, never a fixed 60 s.
        assertEquals(150L, idleChatWatchMs(0L, base = 150L))
        assertEquals(450L, idleChatWatchMs(60_000L, base = 150L))
        assertEquals(900L, idleChatWatchMs(75_000L, base = 150L))
        assertEquals(1_800L, idleChatWatchMs(105_000L, base = 150L))
    }
}
