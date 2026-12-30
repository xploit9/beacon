package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 220, owner 14 Dec 2026: leaving Wi-Fi for 5G left up to 20 s of dead air because the call's network callback only recorded the
 * change. The call now checks its link the moment the network changes — the same short read its probe makes — at most once per 2 s,
 * so a network that flaps adds one check per 2 s instead of one per callback.
 */
class CallNetworkChangeTest {
    private var now = 1_000L
    private val nudge = CallNetworkNudge(nowMillis = { now })

    @Test fun theFirstChangeChecksTheLinkAtOnce() {
        assertTrue("the first change is not held back", nudge.allow())
    }

    @Test fun aFlappingNetworkAddsOneCheckPerTwoSeconds() {
        assertTrue("the first", nudge.allow())
        now += 900
        assertFalse("a second callback inside the gap", nudge.allow())
        now += 1_100
        assertTrue("the gap has passed", nudge.allow())
    }

    @Test fun theGapIsTwoSecondsAndIsTheOnlyBound() {
        assertEquals("the rule the brief names", 2_000L, CALL_NETWORK_NUDGE_MS)
        assertTrue(nudge.allow())
        now += CALL_NETWORK_NUDGE_MS
        assertTrue("exactly the gap is allowed again", nudge.allow())
    }

    @Test fun aSampleThatDidNotChangeTheNetworksDoesNotAskForACheck() {
        // The sampler emits its first sample with changes=0 and only a changed state raises the counter, so the service's own
        // condition is what keeps the call's read to a real change.
        val first = nextNetworkSample(null, CallNetworkState(wifi = true), 0)
        val same = nextNetworkSample(first, CallNetworkState(wifi = true), 900)
        val moved = nextNetworkSample(same, CallNetworkState(wifi = true, cellular = true), 1_800)
        assertEquals("the first sample is not a change", 0, first.changes)
        assertEquals("the same networks are not a change", 0, same.changes)
        assertEquals("the move to cellular is", 1, moved.changes)
    }
}
