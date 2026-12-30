package dev.hermes.android.agentphone

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 271: "Block screenshots" covers every window of Beacon, the agent's phone and the call bubble included. Those windows decide
 * while they are created ([phoneSecure]), so the switch has to answer there and not only on the settings page.
 */
class PhonePrivacyTest {

    @After fun switchOff() = setBlockScreenshots(false)

    @Test fun `the switch is off until the owner turns it on`() {
        assertFalse(phoneSecure(sharingScreen = false))
        assertFalse(blockScreenshots)
    }

    @Test fun `block screenshots covers the phone window too`() {
        setBlockScreenshots(true)

        assertTrue(phoneSecure(sharingScreen = false))
        // The same decision the Compose dialogs take, so a dialog never keeps a flag the window dropped.
        assertTrue(phoneSecurePolicy(sharingScreen = false) == androidx.compose.ui.window.SecureFlagPolicy.SecureOn)
    }

    @Test fun `a call that shares the screen stays secure with the switch off`() {
        setBlockScreenshots(false)

        assertTrue(phoneSecure(sharingScreen = true))
        assertFalse(phoneSecure(sharingScreen = false))
    }
}
