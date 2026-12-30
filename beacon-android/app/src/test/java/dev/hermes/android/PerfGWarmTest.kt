package dev.hermes.android

import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import dev.hermes.android.data.InMemoryProjectionCache
import dev.hermes.android.data.RecentTranscripts
import dev.hermes.android.data.WarmConditions
import dev.hermes.android.data.WarmReads
import dev.hermes.android.data.WarmRow
import dev.hermes.android.data.bearerRefreshDue
import dev.hermes.android.data.returnedSessionRows
import dev.hermes.android.data.startupWarmTargets
import dev.hermes.android.data.warmAllowed
import dev.hermes.android.data.warmChatLimit
import dev.hermes.android.data.warmPlanHolds
import dev.hermes.android.data.warmUnfailed
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * perf-g (Beacon 1.2.10): the warm that makes a first open a saved paint, the failure that waits for new activity instead of the next tick,
 * the list a return paints, and the token refresh that runs ahead of a request instead of inside it. Every rule here is the one the lane's gates name.
 */
class PerfGWarmTest {
    @Test fun aWarmThatFailedWaitsForThatChatsNextActivity() {
        val targets = listOf(WarmRow("chat-1", 1_000L), WarmRow("chat-2", 2_000L), WarmRow("chat-3", 0L))
        // chat-1 failed at its 1 000 stamp: the next tick does not ask again; chat-2 never failed, and chat-3 has no stamp to compare.
        assertEquals("only the chat that still deserves a read", listOf("chat-2", "chat-3"),
            warmUnfailed(targets, mapOf("chat-1" to 1_000L)).map { it.id })
        assertEquals("new activity is a new try", listOf("chat-1", "chat-2", "chat-3"),
            warmUnfailed(targets, mapOf("chat-1" to 1_500L)).map { it.id })
        assertEquals("nothing failed, nothing is skipped", 3, warmUnfailed(targets, emptyMap()).size)
    }

    @Test fun theWarmsTargetsAreTheNewestTenWithoutTheOpenChatTheBeaconChatOrACurrentCopy() {
        val rows = (1..12).map { WarmRow("chat-$it", activityMs = 1_000L * it) }
        val fresh = setOf("chat-1")
        val targets = startupWarmTargets(rows, "beacon", 10, { id -> if (id in fresh) 5_000L else 0L }, now = 5_000L)
        assertEquals("the newest ten, less the current copy", (2..10).map { "chat-$it" }, targets.map { it.id })
        assertFalse("a chat whose saved copy is current is not read again", "chat-1" in targets.map { it.id })
        assertEquals("the capacity under no limit is ten", 10, warmChatLimit(WarmConditions()))
        assertEquals("a metered phone still asks for three", 3, warmChatLimit(WarmConditions(metered = true)))
    }

    @Test fun aWarmOnlyRunsInTheForegroundOnlineAndOffACall() {
        assertTrue(warmAllowed(foreground = true, connected = true, callActive = false))
        assertFalse("nothing loads in the background", warmAllowed(foreground = false, connected = true, callActive = false))
        assertFalse("offline there is nothing to read", warmAllowed(foreground = true, connected = false, callActive = false))
        assertFalse("a call owns the connection", warmAllowed(foreground = true, connected = true, callActive = true))
    }

    /** 1225: the top-N warm and the list tick's warm name the same chats; one read, and a press leaves with the read already on its way. */
    @Test fun aChatIsNeverReadTwiceAndAPressLeavesWithTheReadOnItsWay() = runBlocking {
        withTimeout(5_000L) {
            val reads = WarmReads()
            val owner = reads.start("chat-1", 1_000L)
            assertTrue("the first caller owns the read", owner.owned)
            assertSame("and it is the one on its way", owner.read, reads.start("chat-1", 1_000L).read)
            // S2: one step, so the second caller leaves with the read itself and cannot lose it by asking a second time.
            val joiner = reads.start("chat-1", 1_000L)
            assertFalse("the second caller starts nothing of its own", joiner.owned)
            assertSame("it leaves with the read already on its way", owner.read, joiner.read)
            assertTrue("another chat is a read of its own", reads.start("chat-2", 0L).owned)
            // The press on that chat takes the answer as it leaves, so the tap waits on the same read rather than on a second one.
            val answer = CompletableDeferred<JSONObject>()
            owner.read.complete(answer)
            assertSame("the press waits on the answer already on its way", answer, joiner.read.await())
            reads.end("chat-1", owner)
            assertSame("a join keeps the answer it took after the owner has left", answer, joiner.read.await())
            assertTrue("the key goes with its read", reads.start("chat-1", 1_000L).owned)
            // A read that never leaves leaves no key behind either, and a caller that joined is not left waiting for it.
            val neverLeft = reads.start("chat-3", 0L)
            reads.end("chat-3", neverLeft)
            assertNull("a caller that joined leaves with nothing", neverLeft.read.await())
        }
    }

    /**
     * S1 of audit 53: a read planned before the row this caller holds is not joined, because its copy can be older than that row — the tap would
     * draw it and save it as current. A row with no activity stamp cannot be newer than a planned read, so it takes the one on its way.
     */
    @Test fun aChatThatMovedOnSinceItsReadWasPlannedIsReadAgain() = runBlocking {
        withTimeout(5_000L) {
            val reads = WarmReads()
            val planned = reads.start("chat-1", 1_000L)
            val moved = reads.start("chat-1", 2_000L)
            assertTrue("the chat moved on since that read, so this caller reads for itself", moved.owned)
            assertTrue("on a read of its own", moved.read !== planned.read)
            val same = reads.start("chat-1", 1_000L)
            assertFalse("a row as new as the read leaves with it", same.owned)
            assertSame("which is that same read", planned.read, same.read)
            val unstamped = reads.start("chat-1", 0L)
            assertFalse("a row with no stamp cannot be newer than a planned read", unstamped.owned)
            // 0 is unknown, not old: a read planned with no stamp has nothing to show for a caller whose row does carry one.
            val unknown = WarmReads()
            val plannedUnknown = unknown.start("chat-2", 0L)
            assertTrue("an unknown plan is not trusted with a caller that does know its row", unknown.start("chat-2", 5_000L).owned)
            assertSame("and an unknown row still leaves with the read on its way", plannedUnknown.read, unknown.start("chat-2", 0L).read)
        }
    }

    /** The Beacon chat is read beside the list at sign-in, so its plan has no stamp: the list landing first must not cost it its saved copy. */
    @Test fun aReadIsSavedUnlessItsChatMovedOnAndTheBeaconChatsEarlyReadIsKept() {
        val returnedAt = 6_100L
        val stamp = dev.hermes.android.data.warmReadStamp(readAt = 6_050L, plannedMs = 5_000L, shownMs = 6_000L)
        assertFalse("a readable provisional copy never covers newer activity",
            dev.hermes.android.data.transcriptFresh(stamp, 6_000L, returnedAt))
        assertTrue("the list landed after the Beacon chat's read left", warmPlanHolds(plannedMs = 0L, shownMs = 5_000L, beaconChat = true))
        assertTrue("the saved list's row was older than the one that landed", warmPlanHolds(plannedMs = 5_000L, shownMs = 6_000L, beaconChat = true))
        assertTrue("the row is the one the read was planned at", warmPlanHolds(plannedMs = 5_000L, shownMs = 5_000L, beaconChat = false))
        assertFalse("the chat moved on while the read was out", warmPlanHolds(plannedMs = 5_000L, shownMs = 6_000L, beaconChat = false))
    }

    @Test fun aReturnPaintsTheSavedListWithoutDroppingWhatIsShown() {
        fun listed(id: String, activity: Long, profile: String = "default") =
            JSONObject().put("session_id", id).put("profile", profile).put("updated_at", activity)
        val shown = listOf(listed("a", 300), listed("b", 200))
        val saved = listOf(listed("a", 100), listed("c", 900), listed("other-profile", 900, profile = "work"))
        val painted = returnedSessionRows(shown, saved, "default") { it.optLong("updated_at") }
        assertEquals("the new chat first, then every shown one", listOf("c", "a", "b"), painted.map { it.string("session_id") })
        assertEquals("a shown row is not replaced by an older copy", 300L, painted.first { it.string("session_id") == "a" }.optLong("updated_at"))
        assertEquals("another profile's row is not this list's", 3, painted.size)
    }

    @Test fun aReturnTakesTheNewerSavedRowOverTheShownOne() {
        fun listed(id: String, activity: Long) = JSONObject().put("session_id", id).put("updated_at", activity)
        val painted = returnedSessionRows(listOf(listed("a", 100)), listOf(listed("a", 400)), "default") { it.optLong("updated_at") }
        assertEquals("the row the phone saved while away wins", 400L, painted.single().optLong("updated_at"))
    }

    @Test fun aWarmLeavesTheChatsThePersonJustOpenedInMemory() = runBlocking<Unit> {
        val phone = InMemoryProjectionCache()
        val cache = phone.cache
        val opened = (1..RecentTranscripts.MAX_ENTRIES).map { Scope("https://warm.example", "owner", "default", "chat-$it") }
        opened.forEach { cache.writeSession(it, "saved ${it.session}") }
        opened.forEach { assertEquals("a chat the person opened draws from memory", "saved ${it.session}", cache.recentSession(it)) }
        // The warm's own write: the row through the cache's edit, which is not writeSession, so the four chats the person just opened stay in
        // memory, and this chat's own stale memory copy goes instead of a copy of what was just read.
        val warm = Scope("https://warm.example", "owner", "default", "chat-warm")
        phone.write(warm, "session", "warmed ${warm.session}")
        cache.forgetRecentSession(warm)
        assertEquals("the warmed chat is saved for its own open", "warmed chat-warm", phone.read(warm, "session"))
        assertNull("the warmed chat is not kept in memory", cache.recentSession(warm))
        opened.forEach { assertEquals("warming a chat does not push out a chat just opened", "saved ${it.session}", cache.recentSession(it)) }
    }

    @Test fun aBearerIsRefreshedBeforeItsExpiryAndNeverWithoutOne() {
        val now = 1_700_000_000_000L
        assertTrue("a minute from expiry", bearerRefreshDue(now / 1000 + 60, now))
        assertTrue("inside the lead", bearerRefreshDue(now / 1000 + 30, now))
        assertFalse("ten minutes out is not yet", bearerRefreshDue(now / 1000 + 600, now))
        assertFalse("no expiry known", bearerRefreshDue(0, now))
        assertFalse("already past: the 401 path owns it, and a dead sign-in is retired there instead of asked again here",
            bearerRefreshDue(now / 1000 - 10, now))
        assertFalse("a token with no expiry named", bearerRefreshDue(0, now))
    }
}
