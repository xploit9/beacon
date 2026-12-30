package dev.hermes.android.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallTypeFromChatTest {
    @Test fun composerCanEditAndSendDuringItsOwnCall() {
        val client = Any()
        val scope = Any()
        assertTrue(acceptsComposerEdit(client, client, scope, scope))
        assertTrue(composerSendEnabled(true, false, false, false))
        assertFalse(acceptsComposerEdit(client, Any(), scope, scope))
        assertFalse(composerSendEnabled(true, false, true, false))
        assertFalse(composerSendEnabled(true, false, false, true))
    }
}
