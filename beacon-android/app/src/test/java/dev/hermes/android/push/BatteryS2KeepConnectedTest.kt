package dev.hermes.android.push

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** S2 battery rows on Keep connected's link: 167 (a row that posts nothing under a blocked notification), 166 and 308 (one preview read). */
class BatteryS2KeepConnectedTest {
    private val origin = "https://native.example"
    private val owner = "owner"

    private fun cursors(vararg profiles: String): KeepConnectedCursors {
        val values = mutableMapOf<String, String>()
        return KeepConnectedCursors({ values[it] }, { key, value -> values[key] = value; true })
            .apply { profiles.forEach { reset(origin, owner, it, 0) } }
    }

    private fun event(id: String, kind: String, profile: String = "default") = JSONObject()
        .put("profile", profile).put("event_id", id).put("kind", kind).put("source_ref", "source")

    /** 167: with notifications blocked, rows that post nothing still apply and move the cursor, so a changed chat is not held behind them. */
    @Test fun rowsThatPostNothingApplyAndMoveTheCursorWhileNotificationsAreOff() = runTest {
        val cursors = cursors("default")
        val delivered = mutableListOf<String>()
        val poller = KeepConnectedPoller(
            origin, owner, cursors, { listOf("default") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { _, _ -> KeepConnectedPage(listOf(event("quiet", "chat_changed"), event("busy", "working")), 7) },
            onEvent = { _, event -> delivered += event.optString("event_id") },
            canPresent = { false },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals("the cursor moved past rows that post nothing", 7L, cursors.read(origin, owner, "default"))
        assertEquals(listOf("quiet", "busy"), delivered)
        // Not the 30 s held retry: the next poll holds as usual (240 s on Hermes).
        assertEquals(0L, testScheduler.currentTime)
    }

    /** 167: the same page on the one-poll-for-every-profile route: rows that post nothing apply for their profile and the cursors move. */
    @Test fun silentRowsApplyOnTheMultiProfilePageWhileNotificationsAreOff() = runTest {
        val cursors = cursors("default", "work")
        val delivered = mutableListOf<String>()
        val page = KeepConnectedPage(
            listOf(event("quiet", "chat_changed"), event("done", "activity_end", profile = "work")),
            9, cursors = mapOf("default" to 8L, "work" to 9L),
        )
        val poller = KeepConnectedPoller(
            origin, owner, cursors, { listOf("default", "work") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { _, _ -> page },
            onEvent = { profile, event -> delivered += profile + ":" + event.optString("event_id") },
            canPresent = { false },
            multiProbe = { page },
            multiPoll = { page },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(listOf("default:quiet", "work:done"), delivered)
        assertEquals(8L, cursors.read(origin, owner, "default"))
        assertEquals(9L, cursors.read(origin, owner, "work"))
        assertEquals(0L, testScheduler.currentTime)
    }

    /** 167: one reply among silent rows still holds the whole multi-profile page, so the reply is never lost behind a cursor. */
    @Test fun anAlertAmongSilentRowsHoldsTheMultiProfilePage() = runTest {
        val cursors = cursors("default", "work")
        val delivered = mutableListOf<String>()
        val page = KeepConnectedPage(
            listOf(event("quiet", "chat_changed"), event("reply", "completion", profile = "work")),
            9, cursors = mapOf("default" to 8L, "work" to 9L),
        )
        val poller = KeepConnectedPoller(
            origin, owner, cursors, { listOf("default", "work") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { _, _ -> page },
            onEvent = { profile, event -> delivered += profile + ":" + event.optString("event_id") },
            canPresent = { false },
            multiProbe = { page },
            multiPoll = { page },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(emptyList<String>(), delivered)
        assertEquals(0L, cursors.read(origin, owner, "default"))
        assertEquals(0L, cursors.read(origin, owner, "work"))
        assertEquals(30_000L, testScheduler.currentTime)
    }

    /** An answer holds the CPU until the next request, so a page that waits for alerts lets go before its 30 s wait, on both routes. */
    @Test fun aHeldPageLetsThePhoneSleepBeforeItWaits() = runTest {
        for (multi in listOf(true, false)) {
            val done = mutableListOf<Pair<String, Long>>()
            val start = testScheduler.currentTime
            val page = KeepConnectedPage(listOf(event("reply", "completion")), 9, cursors = if (multi) mapOf("default" to 9L) else null)
            val poller = KeepConnectedPoller(
                origin, owner, cursors("default"), { listOf("default") }, { "default" },
                nowMillis = { testScheduler.currentTime },
                poll = { _, _ -> page },
                onEvent = { _, _ -> },
                canPresent = { false },
                multiProbe = { page },
                multiPoll = { page },
                onProfileDone = { done += it to testScheduler.currentTime - start },
            )
            poller.pollOnce()
            assertEquals("multi=$multi", (if (multi) KeepConnectedService.MULTI_DELIVERY_KEY else "default") to 0L, done.first())
        }
    }

    /** 167: a reply that cannot be shown still waits on Hermes, and the cursor stays, so it arrives once alerts can show. */
    @Test fun anAlertThatCannotShowKeepsItsRowAndWaitsTheHeldRetry() = runTest {
        val cursors = cursors("default")
        val delivered = mutableListOf<String>()
        val poller = KeepConnectedPoller(
            origin, owner, cursors, { listOf("default") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { _, _ -> KeepConnectedPage(listOf(event("reply", "completion")), 9) },
            onEvent = { _, event -> delivered += event.optString("event_id") },
            canPresent = { false },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(0L, cursors.read(origin, owner, "default"))
        assertEquals(emptyList<String>(), delivered)
        assertEquals(30_000L, testScheduler.currentTime)
    }

    /** 167: one reply among silent rows holds the whole page, so the reply is never lost behind the cursor. */
    @Test fun aPageOfSilentRowsAndOneReplyIsHeld() = runTest {
        val cursors = cursors("default")
        val delivered = mutableListOf<String>()
        val poller = KeepConnectedPoller(
            origin, owner, cursors, { listOf("default") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { _, _ -> KeepConnectedPage(listOf(event("busy", "working"), event("reply", "completion")), 9) },
            onEvent = { _, event -> delivered += event.optString("event_id") },
            canPresent = { false },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(0L, cursors.read(origin, owner, "default"))
        assertEquals(30_000L, testScheduler.currentTime)
    }

}
