package dev.hermes.android.data

import dev.hermes.android.ui.setupProbeFailureMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hermes 1.1.0 no longer puts a loopback session token on the dashboard or serve page. */
class H110SetupSignInTest {
    private val origin = "https://hermes.example"
    private val online = ReachNetwork(internetValidated = true)
    private val signInFirst = "Turn on Hermes sign-in first. Set dashboard.public_url on this Hermes."

    @Test fun setupWithoutADashboardTokenNamesSignInAndPublicUrl() {
        val html = "<script>window.__HERMES_AUTH_REQUIRED__=false;</script>"
        val error = runCatching { parseLoopbackSessionToken(html) }.exceptionOrNull()
        assertTrue(error is LoopbackSessionRefreshFailed)
        assertEquals(signInFirst, setupProbeFailureMessage(requireNotNull(error), origin, online))
        assertEquals("Hermes restarted. Paste the link again.", appErrorText(requireNotNull(error)))
    }

    @Test fun theInstalledDashboardTokenStillConnects() {
        val token = "synthetic-loopback-token"
        val html = "<script>window.__HERMES_SESSION_TOKEN__=${JSONObject.quote(token)};</script>"
        assertEquals(token, parseLoopbackSessionToken(html))
    }

    @Test fun aPresentButInvalidDashboardTokenKeepsTheRestartLine() {
        val html = "<script>window.__HERMES_SESSION_TOKEN__=\"\";</script>"
        val failure = runCatching { parseLoopbackSessionToken(html) }.exceptionOrNull()
        assertTrue(failure is LoopbackSessionRefreshFailed)
        assertFalse((failure as LoopbackSessionRefreshFailed).missingSessionToken)
        assertEquals("Hermes restarted. Paste the link again.", appErrorText(failure))
    }
}
