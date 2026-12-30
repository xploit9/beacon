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
    @Test fun elapsedClockUsesRealStartAndFormatsHours() {
        val item = BackgroundActivityItem("process:1", "Background process", "Build", "Running", startedAtSeconds = 1_000L)
        assertEquals("4:12", backgroundElapsedLabel(item, 1_252L))
        assertEquals("1:02:05", backgroundElapsedLabel(item, 4_725L))
        assertEquals("0:00", backgroundElapsedLabel(item, 999L))
        assertNull(backgroundElapsedLabel(item.copy(startedAtSeconds = null), 1_000L))
    }
    @Test fun processOutputIsBoundedAndNotStoredInBackgroundSnapshots() {
        val output = "x".repeat(33_000) + "\nsynthetic result"
        val process = json("session_id" to "one", "command" to "synthetic build", "status" to "running", "output_tail" to output)
        val activity = conversationBackgroundActivity(json("subagents" to JSONArray()), json("processes" to JSONArray().put(process)))
        assertEquals(output.takeLast(32_768), activity.items.single().outputTail)
        val scope = dev.hermes.android.core.Scope("https://example.com", "fixture-owner", "default", "stored-a")
        val saved = BackgroundActivitySnapshot(scope.key, 1_000L, activity).encode().toString()
        assertFalse(saved.contains("synthetic result"))
    }
    @Test fun refreshOnlyRunsForVisibleActiveWork() {
        assertEquals(BackgroundReads(false, false), backgroundTimedReads(null, false, false))
        val active = BackgroundActivitySummary(agents = 1, processes = 1)
        assertEquals(BackgroundReads(false, false), backgroundTimedReads(active, true, false))
        assertEquals(BackgroundReads(false, true), backgroundTimedReads(active, true, true))
        assertEquals(BackgroundReads(true, true), backgroundTimedReads(active, false, true))
        assertEquals(BackgroundReads(true, false), backgroundTimedReads(active, false, false))
    }

    @Test(timeout = 15_000) fun partialRefreshKeepsTheOtherKindWithoutReadingIt() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            val first = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            val before = fixture.requests.size
            val updated = fetchBackgroundActivity(fixture.client, "default", "stored-b", reads = BackgroundReads(true, false), previous = first)
            assertEquals(1, fixture.requests.drop(before).count { it.first == "subagent.list" })
            assertEquals(0, fixture.requests.drop(before).count { it.first == "process.list" })
            assertEquals(first.items.filter { it.id.startsWith("process:") }, updated.items.filter { it.id.startsWith("process:") })
            assertEquals(first.processes, updated.processes)
        }
    }

    @Test fun helperEventsMaintainIdentityProgressAndCompletion() {
        val start = json("event" to "subagent.start", "subagent_id" to "child", "parent_id" to "parent", "goal" to "Research")
        val running = backgroundHelperEvent(BackgroundActivitySummary(processes = 1), start)
        assertEquals(1, running.agents)
        assertEquals("parent", running.items.single().parentId)
        val progress = backgroundHelperEvent(running, json("event" to "subagent.tool", "subagent_id" to "child", "tool_name" to "web_search", "tool_count" to 12))
        assertEquals(12, progress.items.single().steps)
        assertEquals("web_search", progress.items.single().lastTool)
        val thinking = backgroundHelperEvent(progress, json("event" to "subagent.thinking", "subagent_id" to "child"))
        assertTrue(thinking.items.single().eventRevision > progress.items.single().eventRevision)
        val done = backgroundHelperEvent(progress, json("event" to "subagent.complete", "subagent_id" to "child", "status" to "failed"))
        assertEquals(0, done.agents)
        assertEquals(1, done.processes)
        assertEquals("Failed", done.items.single().status)
        assertEquals(done, backgroundHelperEvent(done, json("event" to "subagent.complete")))
    }

    @Test fun anOlderReadCannotEraseAHelperEvent() {
        val memory = BackgroundActivityMemory()
        val before = BackgroundActivitySummary()
        memory.remember("default", "stored-a", before)
        val revision = memory.readRevision()
        memory.recordEvent("default", "stored-a", before, json("event" to "subagent.start", "subagent_id" to "helper"))
        memory.applyRead(revision) { memory.remember("default", "stored-a", before) }
        assertEquals(1, memory.summary("default", "stored-a")?.agents)
    }
    @Test(timeout = 15_000) fun anEmptyFirstOpenSettlesItsRowsFromTheFirstReadAlone() = runBlocking {
        BackgroundActivityFixture(canonical = false).use { fixture ->
            val first = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            assertEquals(listOf("process:process-b"), first.items.map { it.id })
            assertEquals("one inventory for the first resolution", 1, fixture.requests.count { it.first == "session.active_list" })
            assertEquals(1, fixture.requests.count { it.first == "subagent.list" })
            assertEquals(1, fixture.requests.count { it.first == "process.list" })
        }
    }

    @Test(timeout = 15_000) fun aCanonicalClosedChatUsesTheStoredIdWithoutAskingTheLiveInventory() = runBlocking {
        BackgroundActivityFixture(canonical = true).use { fixture ->
            fixture.inventory = json("sessions" to JSONArray())
            val current = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            assertTrue(current.available)
            assertEquals("stored-b", current.runtimeSessionId)
            assertEquals("process:process-b", current.items.single().id)
            assertEquals(0, fixture.requests.count { it.first == "session.active_list" })
            assertTrue(fixture.requests.filter { it.first in setOf("subagent.list", "process.list") }.all { it.second.getString("session_id") == "stored-b" })
        }
    }

    @Test(timeout = 15_000) fun aSecondReadOfTheSameChatSkipsTheInventoryRoundTrip() = runBlocking {
        BackgroundActivityFixture(canonical = false).use { fixture ->
            val first = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            assertEquals("runtime-b", first.runtimeSessionId)
            val inventories = fixture.requests.count { it.first == "session.active_list" }
            val rows = fixture.requests.count { it.first == "process.list" }
            assertEquals(1, inventories)
            val second = fetchBackgroundActivity(fixture.client, "default", "stored-b")
            assertEquals("the remembered runtime needs no inventory", inventories, fixture.requests.count { it.first == "session.active_list" })
            assertEquals("one pair of scoped reads per poll", rows + 1, fixture.requests.count { it.first == "process.list" })
            assertEquals(rows + 1, fixture.requests.count { it.first == "subagent.list" })
            // The running time may tick over between the two reads.
            assertEquals(first.items.map { it.copy(elapsedSeconds = 0) }, second.items.map { it.copy(elapsedSeconds = 0) })
        }
    }

    @Test(timeout = 15_000) fun aRuntimeHermesNoLongerHoldsIsResolvedOnceAndTheNewOwnerAnswers() = runBlocking {
        BackgroundActivityFixture(canonical = false).use { fixture ->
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
        BackgroundActivityFixture(canonical = false).use { fixture ->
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
            assertEquals("stored-b", fixture.requests.single { it.first == "process.kill" }.second.getString("session_id"))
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

    @Test fun distinctReadRequestsCoalesceWithoutEnablingOtherReads() = runBlocking {
        val refresher = BackgroundActivityRefresher()
        refresher.request(reads = BackgroundReads(false, true))
        refresher.request(reads = BackgroundReads(false, false))
        assertTrue(refresher.await(1_000L))
        assertEquals(BackgroundReads(false, true), refresher.takeReads())
        assertFalse(refresher.await(20L))
    }

    @Test fun anEventDuringAReadRequestsOnlyOneFollowUp() = runBlocking {
        val refresher = BackgroundActivityRefresher()
        refresher.beginRead()
        refresher.request(afterRead = true)
        refresher.request(afterRead = true)
        refresher.endRead()
        assertTrue(refresher.await(1_000L))
        assertFalse(refresher.await(20L))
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
