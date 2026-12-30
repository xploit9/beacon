package dev.hermes.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

/** 196: an open Beacon read phone requests every 5 s over HTTP (720 an hour) while Keep connected's own link carries them at once. */
class PhoneRequestPollTest {
    @Test fun theForegroundPollRidesKeepConnectedAtThirtySecondsAndStaysAtFiveWithoutIt() {
        assertEquals(30_000L, phoneRequestPollMillis(linkUp = true))
        assertEquals(5_000L, phoneRequestPollMillis(linkUp = false))
        assertEquals("a release build has no Firebase, so 5 s stays", PHONE_REQUEST_POLL_MILLIS, phoneRequestPollMillis(linkUp = false))
    }
}
