package dev.hermes.android.push

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Battery 1.2.10: one held poll for every profile, and a cursor write only when the cursor really moved. */
class Battery1210PollTest {
    private val origin = "https://native.example"
    private val owner = "owner"

    /** The first connection must survive the callback's own answer at registration: that network is not a change. */
    @Test fun registeringTheDefaultNetworkIsNotANetworkChange() {
        assertFalse(keepConnectedDefaultNetworkChanged(heard = false, previous = null, current = "wifi"))
        assertFalse(keepConnectedDefaultNetworkChanged(heard = true, previous = "wifi", current = "wifi"))
        assertTrue(keepConnectedDefaultNetworkChanged(heard = true, previous = "wifi", current = "cell"))
        assertTrue(keepConnectedDefaultNetworkChanged(heard = true, previous = null, current = "wifi"))
    }

    /** A try cancelled off a blocked interceptor never returns; only its missing request-headers event shows it is stuck. */
    @Test fun aTryThatNeverWroteItsRequestIsStuckAndAWrittenOneIsNot() {
        var now = 0L
        val progress = KeepConnectedTryProgress { now }
        progress.begin("default", 60_000)
        now = 59_999
        assertFalse(progress.stuckBeforeRequest(now, 60_000))
        now = 60_001
        assertTrue(progress.stuckBeforeRequest(now, 60_000))
        progress.requestStarted("default")
        now = 600_000
        assertFalse("a written request waits for its held answer", progress.stuckBeforeRequest(now, 60_000))
        progress.end("default")
        progress.begin("work", 60_000)
        now = 660_002
        assertTrue(progress.stuckBeforeRequest(now, 60_000))
        progress.clear()
        assertFalse(progress.stuckBeforeRequest(now, 60_000))
    }

    private fun cursors(vararg profiles: String): Pair<KeepConnectedCursors, MutableMap<String, String>> {
        val values = mutableMapOf<String, String>()
        val cursors = KeepConnectedCursors({ values[it] }, { key, value -> values[key] = value; true })
        profiles.forEach { cursors.reset(origin, owner, it, 0) }
        return cursors to values
    }

    private fun event(profile: String, id: String, cursor: Long) = JSONObject()
        .put("profile", profile).put("event_id", id).put("kind", "task_result").put("seq", cursor)

    @Test fun onePollCoversEveryProfileAndDeliversEachEventToItsOwnProfile() = runTest {
        val (cursors) = cursors("default", "work")
        val delivered = mutableListOf<String>()
        var multiCalls = 0
        var singleCalls = 0
        val poller = KeepConnectedPoller(
            origin, owner, cursors, { listOf("default", "work") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { profile, after -> singleCalls++; KeepConnectedPage(emptyList(), after) },
            onEvent = { profile, event -> delivered += profile + ":" + event.optString("event_id") },
            multiProbe = { saved ->
                multiCalls++
                KeepConnectedPage(
                    listOf(event("default", "e1", 1), event("work", "e2", 2)), 2,
                    cursors = saved + mapOf("default" to 1L, "work" to 2L),
                )
            },
            multiPoll = { saved -> KeepConnectedPage(emptyList(), saved.values.maxOrNull() ?: 0L, cursors = saved) },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals("one held poll, not one per profile", 1, multiCalls)
        assertEquals(0, singleCalls)
        assertEquals(listOf("default:e1", "work:e2"), delivered)
        assertEquals(1L, cursors.read(origin, owner, "default"))
        assertEquals(2L, cursors.read(origin, owner, "work"))
    }

    @Test fun anOlderPluginWithoutCursorsKeepsThePerProfilePolls() = runTest {
        val (cursors) = cursors("default", "work")
        var singleCalls = 0
        val poller = KeepConnectedPoller(
            origin, owner, cursors, { listOf("default", "work") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { _, after -> singleCalls++; KeepConnectedPage(emptyList(), after) },
            onEvent = { _, _ -> },
            multiProbe = { KeepConnectedPage(emptyList(), 0) },
            multiPoll = { error("the old plugin must not be called for a multi poll") },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals("each profile asked on its own route", 2, singleCalls)
    }

    @Test fun anUnchangedCursorIsNotWrittenAgain() {
        val values = mutableMapOf<String, String>()
        var writes = 0
        val cursors = KeepConnectedCursors({ values[it] }, { key, value -> writes++; values[key] = value; true })
        cursors.reset(origin, owner, "default", 5)
        assertEquals(1, writes)
        cursors.advance(origin, owner, "default", 5)
        assertEquals("a long poll that returned nothing leaves the stored cursor alone", 1, writes)
        cursors.advance(origin, owner, "default", 6)
        assertEquals(2, writes)
    }
}
