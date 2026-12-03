package dev.hermes.android.ui

import dev.hermes.android.BackgroundActivityFixture
import dev.hermes.android.core.json
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The background sheet's remembered runtime and rows, against synthetic Hermes answers only. */
class BackgroundActivityFeedTest {
    @Test(timeout = 15_000) fun anEmptyFirstOpenSettlesItsRowsFromTheFirstReadAlone() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            val first = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            assertEquals(listOf("process:process-b"), first.items.map { it.id })
            assertEquals("one inventory for the first resolution", 1, fixture.requests.count { it.first == "session.active_list" })
            assertEquals(1, fixture.requests.count { it.first == "subagent.list" })
            assertEquals(1, fixture.requests.count { it.first == "process.list" })
        }
    }

    @Test(timeout = 15_000) fun aSecondReadOfTheSameChatSkipsTheInventoryRoundTrip() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            val first = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            assertEquals("runtime-b", first.runtimeSessionId)
            val inventories = fixture.requests.count { it.first == "session.active_list" }
            val rows = fixture.requests.count { it.first == "process.list" }
            assertEquals(1, inventories)
            val second = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            assertEquals("the remembered runtime needs no inventory", inventories, fixture.requests.count { it.first == "session.active_list" })
            assertEquals("one pair of scoped reads per poll", rows + 1, fixture.requests.count { it.first == "process.list" })
            assertEquals(rows + 1, fixture.requests.count { it.first == "subagent.list" })
            assertEquals(first.items, second.items)
        }
    }

    @Test(timeout = 15_000) fun aRuntimeHermesNoLongerHoldsIsResolvedOnceAndTheNewOwnerAnswers() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            assertEquals("runtime-a", fetchBackgroundActivity(fixture.client, "default", "stored-a").runtimeSessionId)
            // Hermes restarted this chat under a new runtime; the old id is refused by the scoped reads.
            fixture.refusedRuntimes += "runtime-a"
            fixture.inventory = json("sessions" to JSONArray().put(json("id" to "runtime-c", "session_key" to "stored-a")))
            fixture.rosters["runtime-c"] = json("subagents" to JSONArray().put(json(
                "subagent_id" to "worker-c", "goal" to "Check synthetic notes", "status" to "running", "started_at" to 100)))
            fixture.processes["runtime-c"] = json("processes" to JSONArray())
            val before = fixture.requests.size
            val second = fetchBackgroundActivity(fixture.client, "default", "stored-a")
            val after = fixture.requests.drop(before)
            val scoped = after.filter { it.first in setOf("subagent.list", "process.list") }
            assertEquals("runtime-c", second.runtimeSessionId)
            assertEquals(listOf("agent:worker-c"), second.items.filter { it.running }.map { it.id })
            assertEquals("the remembered runtime is tried first", "runtime-a", scoped.first().second.getString("session_id"))
            assertEquals("exactly one inventory read resolves the change", 1, after.count { it.first == "session.active_list" })
            assertEquals("the resolved runtime then answers both reads", setOf("runtime-c"), scoped.drop(2).map { it.second.getString("session_id") }.toSet())
            assertEquals("no read before the inventory", 2, after.indexOfFirst { it.first == "session.active_list" })
        }
    }

    @Test(timeout = 15_000) fun aRefusedRuntimeThatDidNotMoveFallsBackOnceAndStaysUnavailable() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            fetchBackgroundActivity(fixture.client, "default", "stored-b")
            fixture.refusedRuntimes += "runtime-b"
            val before = fixture.requests.size
            val current = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            val after = fixture.requests.drop(before)
            assertFalse(current.available)
            assertTrue(current.items.isEmpty())
            assertEquals("the remembered runtime is tried before the fallback inventory", 2, after.indexOfFirst { it.first == "session.active_list" })
            assertEquals(1, after.count { it.first == "session.active_list" })
            assertEquals("no retry at an id the inventory still names", 2, after.count { it.first in setOf("subagent.list", "process.list") })
        }
    }

    @Test(timeout = 15_000) fun aStopWithAKnownRuntimeNeverInventoriesAgain() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            val before = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            val row = before.items.single()
            val inventories = fixture.requests.count { it.first == "session.active_list" }
            val outcome = stopBackgroundActivity(fixture.client, "default", "stored-b", row)
            assertEquals("", outcome.failure)
            assertEquals("Stop used the remembered runtime", inventories, fixture.requests.count { it.first == "session.active_list" })
            assertEquals("runtime-b", fixture.requests.single { it.first == "process.kill" }.second.getString("session_id"))
        }
    }

    @Test(timeout = 15_000) fun openingWhileAReadRunsNeverStacksASecondRead() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            fixture.holdMethod = "process.list"
            val refresher = BackgroundActivityRefresher()
            val job = launch(Dispatchers.Default) {
                pollBackgroundActivity(
                    "default", "stored-a",
                    client = { fixture.client },
                    isCurrent = { true },
                    update = {},
                    pause = { refresher.await(60_000L) },
                    refresher = refresher,
                )
            }
            try {
                fixture.held.await()
                refresher.request()
                refresher.request()
                delay(150)
                assertEquals("one read in flight; a new open does not stack another", 1, fixture.requests.count { it.first == "process.list" })
                assertEquals(1, fixture.requests.count { it.first == "subagent.list" })
            } finally {
                job.cancelAndJoin()
            }
        }
    }

    @Test fun repeatedOpenRequestsWhileIdleCoalesceToOneWake() = runBlocking {
        val refresher = BackgroundActivityRefresher()
        refresher.request()
        refresher.request()
        assertTrue("the first wake is delivered", refresher.await(1_000L))
        assertFalse("two opens are one read request", refresher.await(20L))
    }

    @Test fun theMemoryIsScopedToTheChatAndProfile() {
        val memory = BackgroundActivityMemory(limit = 2)
        val rows = BackgroundActivitySummary(agents = 1, runtimeSessionId = "runtime-a")
        memory.remember("default", "stored-a", rows)
        assertEquals(rows, memory.summary("default", "stored-a"))
        assertEquals("runtime-a", memory.runtime("default", "stored-a"))
        assertNull("another profile never borrows this chat's runtime", memory.summary("coder", "stored-a"))
        assertNull(memory.summary("default", "stored-b"))
        memory.remember("default", "stored-b", rows.copy(runtimeSessionId = "runtime-b"))
        memory.remember("default", "stored-c", rows.copy(runtimeSessionId = "runtime-c"))
        assertNull("only the newest two chats are kept", memory.summary("default", "stored-a"))
        assertEquals("runtime-c", memory.runtime("default", "stored-c"))
    }
}
