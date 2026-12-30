package dev.hermes.android.data

import org.junit.Assert.*
import org.junit.Test

class NativeMissingConversationTest {
    @Test fun missingNativeSessionIsDistinctFromUnknownDeliveryAndAuthFailure() {
        assertTrue(missingNativeConversation(ApiFailure(4007, "session not found")))
        assertTrue(missingNativeConversation(ApiFailure(404, "Not found")))
        assertFalse(missingNativeConversation(ApiFailure(4007, "session_key required")))
        assertFalse(missingNativeConversation(ApiFailure(401, "Sign in again")))
        assertFalse(missingNativeConversation(ApiFailure(503, "Busy")))
        assertFalse(missingNativeConversation(java.io.IOException("Timed out")))
    }

    @Test fun onlyARefusalThatCanMeanTheProfileAsksForTheProfiles() {
        assertTrue(profileMayBeGone(ApiFailure(404, "Profile 'coder' does not exist.")))
        assertTrue(profileMayBeGone(java.io.IOException("Bind failed", ApiFailure(4064, "profile 'coder' not found"))))
        assertTrue(profileMayBeGone(ApiFailure(403, "Profile not authorized", plugin = true)))
        assertFalse("Beacon is off there", profileMayBeGone(ApiFailure(403, "Plugin not authorized", plugin = true)))
        assertFalse(profileMayBeGone(ApiFailure(403, "Access denied")))
        assertFalse(profileMayBeGone(ApiFailure(500, "Internal error")))
        assertFalse(profileMayBeGone(java.net.ConnectException("Connection refused")))
        assertFalse(profileMayBeGone(null))
    }
}
