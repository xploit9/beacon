package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 195, owner 14 Dec 2026: a call entry nobody touched renewed its warm-up at every idle limit, all night, paying for sessions
 * nobody used. After two whole limits it now rests, and a touch, the Call press or the entry returning warms it again. The
 * engine itself needs an Application, so the rule is checked directly and the counter's three places are read from the source.
 */
class VoicePrewarmRenewalTest {
    private val module = listOf(".", "app", "beacon-android/app").map { File(it) }.first { File(it, "src/main/assets/native-locales.json").isFile }
    private val prewarm = File(module, "src/main/java/dev/hermes/android/voice/VoicePrewarm.kt").readText().replace("\r\n", "\n")

    @Test fun twoWholeIdleLimitsWithNoTouchAndItRests() {
        assertTrue("the first limit renews", warmRenewsAtLimit("gemini", renewals = 0))
        assertTrue("the second too", warmRenewsAtLimit("openai", renewals = 1))
        assertFalse("after two renewals with no touch it rests", warmRenewsAtLimit("gemini", renewals = WARM_RENEWALS_BEFORE_REST))
        assertFalse("and stays rested for every later look", warmRenewsAtLimit("gemini", renewals = 7))
        // Grok bills every open minute, so it never renews on its own.
        assertFalse("grok still rests at the first limit", warmRenewsAtLimit("grok", renewals = 0))
        assertEquals(2, WARM_RENEWALS_BEFORE_REST)
    }

    @Test fun theLimitIsTheProvidersOwn() {
        assertEquals(240_000L, warmIdleLimitMs("gemini"))
        assertEquals(240_000L, warmIdleLimitMs("openai"))
        assertEquals(60_000L, warmIdleLimitMs("grok"))
    }

    @Test fun theEngineCountsTheRenewalAndRestsThroughTheRule() {
        assertTrue("the renewal site asks the rule",
            "!warmRenewsAtLimit(credentials.provider, renewals) -> { rested = key; warm = null; current.close(); null }" in prewarm)
        assertTrue("and counts each renewal it makes", "else -> { renewals++; current.close(); open() }" in prewarm)
    }

    @Test fun aTouchTheCallPressOrTheEntryReturningStartsTheCountAgain() {
        assertTrue("the Call press and a touch clear the count", "rested = null; renewals = 0" in prewarm)
        assertTrue("so does a call that takes the session", "warm = null; rested = null; renewals = 0; armedAt = -1L" in prewarm)
        assertTrue("and a newly shown entry", "if (visible && changed) engine?.pressed(arm = false)" in prewarm)
    }
}
