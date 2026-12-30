package dev.hermes.android.ui

import dev.hermes.android.BackgroundActivityFixture
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundActivityRefreshTest {
    @Test fun aSubagentEventRequestsARosterReadEvenWhenTheLastStateIsAvailable() {
        val scope = Scope("https://example.com", "fixture-owner", "default", "stored-a")
        val memory = BackgroundActivityMemory()
        val previous = BackgroundActivitySummary(available = true, processes = 1)
        memory.remember(scope.profile, scope.session, previous)
        val requests = mutableListOf<BackgroundReads>()

        val updated = recordBackgroundHelperEvent(memory, scope, previous,
            json("event" to "subagent.start", "subagent_id" to "child", "goal" to "Synthetic research"), requests::add)

        assertEquals(listOf(BackgroundReads(true, false)), requests)
        assertEquals(1, updated.agents)
        assertEquals(updated, memory.summary(scope.profile, scope.session))
    }

    @Test fun aSubagentEventRestoresAFullReadWhenTheLastStateIsUnavailable() {
        val scope = Scope("https://example.com", "fixture-owner", "default", "stored-b")
        val memory = BackgroundActivityMemory()
        val previous = BackgroundActivitySummary(available = false, processes = 1)
        val requests = mutableListOf<BackgroundReads>()

        recordBackgroundHelperEvent(memory, scope, previous,
            json("event" to "subagent.start", "subagent_id" to "child", "goal" to "Synthetic research"), requests::add)

        assertEquals(listOf(BackgroundReads(true, true)), requests)
    }

    @Test fun chatReattachRequestsAFullReadEvenDuringAnotherRead() = runBlocking {
        val refresher = BackgroundActivityRefresher()
        refresher.beginRead()
        requestBackgroundReattach(refresher, "stream-1")
        refresher.endRead()

        assertTrue("the re-attach wake is not lost", refresher.await(1_000L))
        assertEquals(BackgroundReads(true, true), refresher.takeReads())
        requestBackgroundReattach(refresher, "")
        assertTrue("detaching wakes the poll without widening its read", refresher.await(20L))
        assertEquals(BackgroundReads(false, false), refresher.takeReads())
    }

    @Test(timeout = 15_000) fun aReconnectChecksUntilTheQueuedReadHasAlsoFailed() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            val refresher = BackgroundActivityRefresher()
            val statuses = mutableListOf<String>()
            var shown = BackgroundActivitySummary(available = false, checking = true)
            var polls = 0
            fixture.failMethod = "process.list"
            fixture.beforeReply = { method ->
                if (method == "process.list") {
                    if (polls == 0) requestBackgroundReattach(refresher, "resumed-stream")
                    else refresher.request(afterRead = true, reads = BackgroundReads(false, false))
                }
            }

            pollBackgroundActivity("default", "stored-b", { fixture.client }, { polls < 2 },
                update = { shown = reconcileBackgroundActivity(shown, it); statuses += backgroundActivityStatus(shown) },
                pause = { polls++ }, refresher = refresher)

            assertEquals(listOf("Checking", "Can't check now"), statuses)
            assertEquals(2, fixture.requests.count { it.first == "process.list" })
        }
    }

    @Test(timeout = 15_000) fun reattachBeforeThePollStartsWidensThatFirstRead() = runBlocking {
        BackgroundActivityFixture().use { fixture ->
            val refresher = BackgroundActivityRefresher()
            requestBackgroundReattach(refresher, "stream-1")
            var current = true

            pollBackgroundActivity(
                "default", "stored-a",
                client = { fixture.client },
                isCurrent = { current },
                update = { current = false },
                pause = { },
                refresher = refresher,
                reads = { BackgroundReads(false, false) },
            )

            assertEquals("beginRead must not clear the re-attach roster read", 1,
                fixture.requests.count { it.first == "subagent.list" })
            assertEquals(1, fixture.requests.count { it.first == "process.list" })
        }
    }
}
