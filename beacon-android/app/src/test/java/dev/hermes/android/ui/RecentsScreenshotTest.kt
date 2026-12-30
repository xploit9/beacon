package dev.hermes.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 271: "Private screen" hands the task switcher a blank thumbnail, so the last chat is not on show to whoever glances at the
 * phone's Recents. The decision is one function because two places take it: the app stops (the thumbnail is snapshotted then) and
 * the owner flips the switch while the app is open.
 */
class RecentsScreenshotTest {

    @Test fun `off by default, so the thumbnail shows the app`() {
        assertTrue(recentsScreenshotAllowed("off", privateScreen = false))
    }

    @Test fun `the switch hides the thumbnail whatever the lock says`() {
        assertFalse(recentsScreenshotAllowed("off", privateScreen = true))
        assertFalse(recentsScreenshotAllowed("1m", privateScreen = true))
    }

    @Test fun `lock beacon already hides it, as 270 left it`() {
        for (choice in lockChoices - "off") assertFalse("$choice let the thumbnail through", recentsScreenshotAllowed(choice, privateScreen = false))
        assertTrue(recentsScreenshotAllowed("off", privateScreen = false))
    }

    @Test fun `an older Android and a video hide the picture with a secure window, and nobody else loses screenshots`() {
        assertTrue(recentsNeedsSecureWindow(allowRecents = false, video = false, sdk = 32))
        assertTrue(recentsNeedsSecureWindow(allowRecents = false, video = true, sdk = 36))
        assertFalse(recentsNeedsSecureWindow(allowRecents = false, video = false, sdk = 33))
        for (video in listOf(true, false)) for (sdk in listOf(29, 32, 33, 36)) assertFalse(recentsNeedsSecureWindow(allowRecents = true, video, sdk))
    }
}
