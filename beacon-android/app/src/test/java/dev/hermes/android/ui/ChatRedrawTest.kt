package dev.hermes.android.ui

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Composition
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

/** What typing a letter or a streamed frame works out again, counted in a composition with no screen. */
class ChatRedrawTest {
    private var builds = 0

    /** A catalog row that counts how often its description is read: the list's build reads it, a redraw must not. */
    private inner class Row(name: String) : JSONObject() {
        init { put("name", name).put("description", "Hermes words (usage: /$name)") }
        override fun optString(key: String?, defaultValue: String?): String {
            if (key == "description") builds++
            return super.optString(key, defaultValue)
        }
    }

    @Test fun `the slash list is built once per catalog, not per letter`() {
        var catalog by mutableStateOf(JSONObject().put("commands", JSONArray().put(Row("help")).put(Row("learn"))))
        var privateChat by mutableStateOf(false)
        var draft by mutableStateOf("")
        var offered = emptyList<JSONObject>()
        var redraws = 0
        composed({
            draft
            redraws++
            offered = rememberOfferedCommands(catalog, privateChat)
        }) { redraw ->
            val first = offered
            val built = builds
            for (word in listOf("/", "/h", "/he")) { draft = word; redraw() }
            assertEquals("the letters redrew", 4, redraws)
            assertEquals("descriptions read for three letters", 0, builds - built)
            assertSame(first, offered)

            privateChat = true; redraw()
            assertEquals(listOf("help"), offered.map { it.getString("name") })
            val private = offered
            catalog = JSONObject().put("commands", JSONArray().put(Row("status"))); redraw()
            assertNotSame(private, offered)
            assertEquals(listOf("status"), offered.map { it.getString("name") })
        }
    }

    @Test fun `a row with no background work gets the same empty list each time`() {
        val rows = listOf(JSONObject().put("role", "user").put("platform_message_id", "turn-1"))
        assertSame(rowTurnActivity(emptyList(), rows, 0), rowTurnActivity(emptyList(), rows, 0))
    }

    /** U-E: a parse takes 100 ms here and a piece lands every 40 ms. */
    @Test fun `live text moves while pieces arrive faster than one parse`() = runTest {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val running = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NothingApplier(), recomposer)
        var text by mutableStateOf("a")
        var shown = ""
        composition.setContent {
            val parsed by newestResult(text, "", Unit) { delay(100); it }
            shown = parsed
        }
        fun frame() { runCurrent(); Snapshot.sendApplyNotifications(); runCurrent(); clock.sendFrame(0); runCurrent() }
        val whileArriving = LinkedHashSet<String>()
        repeat(10) {
            text += "b"
            frame()
            advanceTimeBy(40)
            frame()
            if (shown.isNotEmpty()) whileArriving += shown
        }
        assertEquals("texts shown while ten pieces arrive", 4, whileArriving.size)
        advanceUntilIdle()
        frame()
        assertEquals("the last text stands", "a" + "b".repeat(10), shown)
        composition.dispose()
        recomposer.cancel()
        running.join()
    }

    private class NothingApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) = Unit
        override fun insertBottomUp(index: Int, instance: Unit) = Unit
        override fun remove(index: Int, count: Int) = Unit
        override fun move(from: Int, to: Int, count: Int) = Unit
        override fun onClear() = Unit
    }

    /** [redraw] in [steps] applies the state written since the last one. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun composed(content: @Composable () -> Unit, steps: (redraw: () -> Unit) -> Unit) = runTest {
        val clock = BroadcastFrameClock()
        val recomposer = Recomposer(coroutineContext + clock)
        val running = launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        val composition = Composition(NothingApplier(), recomposer)
        composition.setContent(content)
        runCurrent()
        steps { Snapshot.sendApplyNotifications(); runCurrent(); clock.sendFrame(0); runCurrent() }
        composition.dispose()
        recomposer.cancel()
        running.join()
    }
}
