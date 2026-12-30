package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.retainedEvents
import java.io.IOException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** Row 22: which helpers of a profile run, from Hermes' roster and the open chat's own events. */
@OptIn(ExperimentalCoroutinesApi::class)
class HelpersAtWorkTest {
    private fun task(id: String, status: String = "running", at: Double = 0.0) = json("subagent_id" to id, "goal" to "Synthetic task", "status" to status, "started_at" to at)
    private fun roster(vararg chats: Pair<String, List<JSONObject>>) =
        json("sessions" to JSONArray(chats.map { (id, tasks) -> json("session_id" to id, "tasks" to JSONArray(tasks)) }))
    private fun event(kind: String, id: String, status: String = "") = json("event" to "subagent.$kind", "subagent_id" to id, "status" to status)

    /** A Hermes whose answer the case sets, and what the ball was told, over the test's own clock. */
    private class Watched(scope: TestScope) {
        var answer: () -> JSONObject = { JSONObject().put("sessions", JSONArray()) }
        var privateChats = emptySet<String>()
        var reads = 0
        var saving = false
        var ends: () -> List<JSONObject> = { emptyList() }
        val askedForEnds = mutableListOf<String>()
        val events = MutableSharedFlow<JSONObject>()
        val told = mutableListOf<HelpersAtWork>()
        val last get() = told.last()

        init {
            val watch = HelperWatch({ reads++; answer() to privateChats }, events, { askedForEnds += it; ends() }, { saving }, now = { scope.testScheduler.currentTime })
            scope.backgroundScope.launch { watch.helpers.collect { told += it } }
            scope.runCurrent()
        }
    }

    @Test fun everyChatOfTheProfileCountsTheOldestFirstAndAPrivateOneDoesNot() = runTest {
        val hermes = Watched(this)
        hermes.privateChats = setOf("chat-private")
        hermes.answer = { roster("chat-a" to listOf(task("late", at = 9.0), task("early", at = 2.0)), "chat-b" to listOf(task("middle", at = 5.0)), "chat-private" to listOf(task("hidden"))) }
        advanceTimeBy(HELPERS_IDLE_MS + 1)
        assertEquals(HelpersAtWork(listOf("early", "middle", "late")), hermes.last)
    }

    @Test fun hermesIsAskedSoonerWhileAHelperRunsAndAtOnceWhenTheOpenChatStartsOne() = runTest {
        val hermes = Watched(this)
        assertEquals(1, hermes.reads)
        advanceTimeBy(HELPERS_IDLE_MS - 1)
        assertEquals(1, hermes.reads)
        hermes.answer = { roster("chat-a" to listOf(task("one"))) }
        hermes.events.emit(event("start", "one"))
        runCurrent()
        assertEquals(2, hermes.reads)
        assertEquals(listOf("one"), hermes.last.running)
        advanceTimeBy(HELPERS_BUSY_MS + 1)
        assertEquals(3, hermes.reads)
        // What a helper says while it works asks for nothing.
        hermes.events.emit(event("progress", "one"))
        runCurrent()
        assertEquals(3, hermes.reads)
    }

    @Test fun aHelperThatIsDoneGoesAtOnceAndARosterThatStillNamesItDoesNotBringItBack() = runTest {
        val hermes = Watched(this)
        hermes.answer = { roster("chat-a" to listOf(task("one"), task("two", at = 1.0))) }
        advanceTimeBy(HELPERS_IDLE_MS + 1)
        hermes.events.emit(event("complete", "one", "completed"))
        runCurrent()
        assertEquals(HelpersAtWork(listOf("two")), hermes.last)
        assertEquals(1, hermes.told.count { it.running == listOf("one", "two") })
    }

    @Test fun aFailedOrStoppedHelperFadesAndOneThatIsJustGoneIsDone() = runTest {
        val hermes = Watched(this)
        hermes.answer = { roster("chat-a" to listOf(task("failed"), task("stopped", at = 1.0), task("done", at = 3.0))) }
        advanceTimeBy(HELPERS_IDLE_MS + 1)
        hermes.answer = { roster() }
        hermes.events.emit(event("complete", "failed", "failed"))
        hermes.events.emit(event("complete", "stopped", "interrupted"))
        runCurrent()
        assertEquals(HelpersAtWork(emptyList(), setOf("failed", "stopped")), hermes.last)
    }

    /** Hermes' helpers run on after the reply that started them; Beacon hears no event of the chat then, only its ring still holds the end. */
    @Test fun aHelperThatFailsAfterTheReplyFadesByWhatItsChatStillKeeps() = runBlocking {
        val ring = listOf("failed" to "failed", "done" to "completed").mapIndexed { index, (id, status) ->
            json("seq" to index + 8, "type" to "subagent.complete", "payload" to json("subagent_id" to id, "status" to status)) }
        for (authority in listOf(false, true)) {
            var running = listOf(task("failed"), task("done", at = 1.0))
            val hermes = SideQuestionTest.RpcFixture(authority, ring = ring, evictedThrough = 7L, answer = { method -> if (method == "subagent.roster") roster("stored-a" to running) else null })
            val asked = mutableListOf<String>()
            val watch = HelperWatch({ hermes.client.nativeRpc("subagent.roster") to emptySet() }, emptyFlow(),
                { chat -> asked += chat; hermes.client.retainedEvents(chat, "subagent.complete").orEmpty() }, { false }, now = { 0L })
            try {
                val told = mutableListOf<HelpersAtWork>()
                val last = withTimeout(10_000L) { watch.helpers.onEach { told += it; running = emptyList() }.first { it.running.isEmpty() } }
                assertEquals(listOf("failed", "done"), told.first().running)
                assertEquals(HelpersAtWork(faded = setOf("failed")), last)
                assertEquals(listOf("stored-a"), asked)
            } finally { hermes.client.closeNative() }
        }
    }

    @Test fun anEndNobodyCanTellIsAskedForOnceAndCountsAsDone() = runTest {
        val hermes = Watched(this)
        hermes.ends = { throw IOException("Synthetic: no answer") }
        hermes.answer = { roster("chat-a" to listOf(task("one"), task("two", at = 1.0))) }
        advanceTimeBy(HELPERS_IDLE_MS + 1)
        hermes.answer = { roster() }
        advanceTimeBy(3 * HELPERS_IDLE_MS)
        assertEquals(HelpersAtWork(), hermes.last)
        assertEquals(listOf("chat-a"), hermes.askedForEnds)
    }

    @Test fun withBatterySaverHermesIsAskedLessOften() = runTest {
        val hermes = Watched(this)
        hermes.saving = true
        advanceTimeBy(HELPERS_IDLE_MS + 1)
        val reads = hermes.reads
        advanceTimeBy(HELPERS_IDLE_MS * (HELPERS_SAVING - 1))
        assertEquals(reads, hermes.reads)
        advanceTimeBy(HELPERS_IDLE_MS + 1)
        assertEquals(reads + 1, hermes.reads)
    }

    @Test fun offlineTheHelpersStayForTheGraceThenFade() = runTest {
        val hermes = Watched(this)
        hermes.answer = { roster("chat-a" to listOf(task("one"))) }
        advanceTimeBy(HELPERS_IDLE_MS + 1)
        hermes.answer = { throw IOException("Synthetic: no connection") }
        advanceTimeBy(HELPERS_GRACE_MS - HELPERS_BUSY_MS)
        assertEquals(listOf("one"), hermes.last.running)
        advanceTimeBy(2 * HELPERS_BUSY_MS)
        assertEquals(HelpersAtWork(emptyList(), setOf("one")), hermes.last)
        // Back online it runs on, and is shown again.
        hermes.answer = { roster("chat-a" to listOf(task("one"))) }
        advanceTimeBy(HELPERS_IDLE_MS + 1)
        assertEquals(HelpersAtWork(listOf("one")), hermes.last)
    }

    @Test fun aHermesWithoutARosterIsAskedOnce() = runTest {
        val hermes = Watched(this)
        hermes.answer = { throw ApiFailure(-32601, "unknown method: subagent.roster") }
        advanceTimeBy(HELPERS_IDLE_MS + 1)
        val reads = hermes.reads
        advanceTimeBy(20 * HELPERS_IDLE_MS)
        assertEquals(reads, hermes.reads)
        assertEquals(HelpersAtWork(), hermes.last)
    }
}
