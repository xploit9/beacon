package dev.hermes.android

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.ApiFailure
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject

/** The helpers Hermes runs in one profile, the oldest first. One that is gone from [running] finished, unless [faded] names it: that one failed, was stopped or went out of sight. */
internal data class HelpersAtWork(val running: List<String> = emptyList(), val faded: Set<String> = emptySet())

internal const val HELPERS_BUSY_MS = 2_000L
internal const val HELPERS_IDLE_MS = 10_000L
/** With Battery Saver or Data Saver on, Hermes is asked this many times less often. */
internal const val HELPERS_SAVING = 6
/** A helper whose end nobody told waits this long for it before it counts as done. */
internal const val HELPERS_END_MS = 8_000L
/** A read may fail for this long before the helpers it last named are given up. */
internal const val HELPERS_GRACE_MS = 20_000L

private val HELPER_FAILS = setOf("failed", "error", "timeout", "interrupted", "cancelled", "killed")
private val HELPER_MOVES = setOf("subagent.spawn_requested", "subagent.start", "subagent.complete")

/**
 * Row 22: one profile's running helpers, over all its chats. [read] is Hermes' `subagent.roster`, which names only what runs, and the chats this phone knows as
 * private, whose helpers are not counted. How a helper ended is told by [events], those of the open chat while its reply runs; they also ask for the next
 * read at once. A helper that leaves the roster untold outlived that reply: [ends] is asked once for what its chat still keeps, and answers for the open chat only.
 */
internal class HelperWatch(
    private val read: suspend () -> Pair<JSONObject, Set<String>>, private val events: Flow<JSONObject>,
    private val ends: suspend (chat: String) -> List<JSONObject>, private val saving: () -> Boolean,
    private val now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) {
    private var at = HelpersAtWork()
    private var heardAt = now()
    /** Hermes tells the end before it takes the helper off its roster; without this it would come back for a moment. */
    private val ended = mutableSetOf<String>()
    /** The chat each running helper works for. */
    private var chats = emptyMap<String, String>()

    private fun become(running: List<String>, failed: Set<String>): HelpersAtWork {
        at = HelpersAtWork(running, (at.faded + failed) - running.toSet())
        return at
    }

    private suspend fun roster(answer: JSONObject, privateChats: Set<String>): HelpersAtWork {
        if (answer.optJSONArray("sessions") == null) throw IOException("Invalid helper roster")
        val tasks = answer.rows("sessions").filterNot { it.string("session_id") in privateChats }.flatMap { chat -> chat.rows("tasks").map { chat.string("session_id") to it } }
            .filter { (_, task) -> task.string("status") == "running" && task.string("subagent_id").isNotBlank() }.sortedBy { (_, task) -> task.optDouble("started_at", Double.MAX_VALUE) }
        val working = tasks.associate { (chat, task) -> task.string("subagent_id") to chat }
        val gone = at.running.toSet() - working.keys
        gone.mapNotNull(chats::get).distinct().forEach { chat -> told(chat).filter { it.string("subagent_id") in gone }.forEach { end(it) } }
        chats = working
        return become(working.keys.toList() - ended, emptySet())
    }

    private suspend fun told(chat: String): List<JSONObject> = try { withTimeoutOrNull(HELPERS_END_MS) { ends(chat) }.orEmpty() }
        catch (error: CancellationException) { throw error } catch (_: Exception) { emptyList() }

    private fun event(event: JSONObject): HelpersAtWork {
        val id = event.string("subagent_id").ifBlank { return at }
        if (event.string("event") != "subagent.complete") { ended -= id; return at }
        return end(event)
    }

    private fun end(event: JSONObject): HelpersAtWork {
        val id = event.string("subagent_id")
        ended += id
        // Also one the roster has dropped already: its end can be told after the read that missed it.
        return become(at.running - id, if (event.string("status") in HELPER_FAILS) setOf(id) else emptySet())
    }

    val helpers: Flow<HelpersAtWork> = channelFlow {
        val wake = Channel<Unit>(Channel.CONFLATED)
        launch { events.filter { it.string("event") in HELPER_MOVES }.collect {
            val before = at
            if (event(it) != before) send(at)
            wake.trySend(Unit)
        } }
        while (true) {
            try {
                val (answer, privateChats) = read()
                send(roster(answer, privateChats))
                heardAt = now()
            } catch (error: CancellationException) { throw error
            } catch (error: Exception) {
                val unknown = error is ApiFailure && error.status == -32601
                if (unknown || now() - heardAt >= HELPERS_GRACE_MS) send(become(emptyList(), at.running.toSet()))
                // An older Hermes has no roster; the next time a ball shows asks again.
                if (unknown) awaitCancellation()
            }
            withTimeoutOrNull((if (at.running.isEmpty()) HELPERS_IDLE_MS else HELPERS_BUSY_MS) * (if (saving()) HELPERS_SAVING else 1)) { wake.receive() }
        }
    }
}
