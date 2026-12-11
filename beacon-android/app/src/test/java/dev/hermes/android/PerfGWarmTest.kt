package dev.hermes.android

import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import dev.hermes.android.data.InMemoryProjectionCache
import dev.hermes.android.data.RecentTranscripts
import dev.hermes.android.data.WarmConditions
import dev.hermes.android.data.WarmRow
import dev.hermes.android.data.bearerRefreshDue
import dev.hermes.android.data.returnedSessionRows
import dev.hermes.android.data.startupWarmTargets
import dev.hermes.android.data.warmAllowed
import dev.hermes.android.data.warmChatLimit
import dev.hermes.android.data.warmUnfailed
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
