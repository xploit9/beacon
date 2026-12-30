package dev.hermes.android.push

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 473: while Keep connected is reconnecting, turning the screen on or unlocking retries at once. */
class KeepConnectedWakeTest {
    @Test fun screenOnAndUnlockBothAskAReconnectingLinkToTryNow() {
        assertTrue(keepConnectedWakeWantsRetry("android.intent.action.SCREEN_ON"))
        assertTrue(keepConnectedWakeWantsRetry("android.intent.action.USER_PRESENT"))
        assertFalse(keepConnectedWakeWantsRetry("android.intent.action.SCREEN_OFF"))
        assertFalse(keepConnectedWakeWantsRetry(null))
    }
}
