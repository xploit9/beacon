package dev.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A fresh sign-in owns the screen while an old sign-out finishes; only a background reconnect waits. */
class ConnectDuringSignOutTest {
    @Test fun anExplicitSignInStartsWhileTheOldSignOutFinishes() {
        assertTrue(connectMayStart(explicitSignIn = true, signingOut = true, foreground = true))
        assertTrue(connectMayStart(explicitSignIn = true, signingOut = true, foreground = false))
    }

    @Test fun aBackgroundReconnectStillWaitsForTheSignOut() {
        assertFalse(connectMayStart(explicitSignIn = false, signingOut = true, foreground = true))
        assertFalse(connectMayStart(explicitSignIn = false, signingOut = false, foreground = false))
        assertTrue(connectMayStart(explicitSignIn = false, signingOut = false, foreground = true))
    }
}
