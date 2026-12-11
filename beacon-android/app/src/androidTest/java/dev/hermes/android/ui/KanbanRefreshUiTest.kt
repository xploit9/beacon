package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import android.os.SystemClock
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.boardStatuses
import dev.hermes.android.data.kanbanBoardKey
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** perf-d: a board already on the phone opens as the board, and its refresh stays behind the cards. */
class KanbanRefreshUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val board = KanbanBoardHarness(compose)
    private val loadingBar = SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo)
    private val kanbanPaths = setOf("/api/plugins/kanban/boards", "/api/plugins/kanban/board")

    private fun boardDocument(tasks: List<JSONObject>) = json("columns" to JSONArray(boardStatuses.keys.map { status ->
        json("name" to status, "tasks" to JSONArray(tasks.filter { it.string("status") == status }))
    }))

    private fun cache(vm: BeaconViewModel, tasks: List<JSONObject>) {
        vm.storeData(KANBAN_BOARDS_KEY, json(
            "boards" to JSONArray().put(json("slug" to "default", "name" to "Personal")),
            "current" to "default",
        ))
        vm.storeData(kanbanBoardKey("default"), boardDocument(tasks))
    }

    @Test fun savedBoardPaintsImmediatelyAndAQuietRefreshKeepsTheBoardReadFirst() = board.run(
        listOf(syntheticTask("t_saved", "Saved card", "todo")),
    ) { vm, fixture ->
        cache(vm, listOf(syntheticTask("t_saved", "Saved card", "todo")))
        // A long first read makes the base's loading bar visible at the assertion, and a serial list-then-board
        // pass would take 12 s; the fixed entry runs both reads at once and finishes near 6 s.
        fixture.restDelayMs = 6_000
        compose.setContent { NativeLocalization("en") { BeaconTheme { KanbanScreen(vm) } } }

        compose.onNodeWithText("Saved card").assertIsDisplayed()
        assertTrue("a saved board must not show a loading bar",
            compose.onAllNodes(loadingBar).fetchSemanticsNodes().isEmpty())
        assertTrue("a saved board must not show the first-read skeleton",
            compose.onAllNodesWithTag("kanban-skeleton").fetchSemanticsNodes().isEmpty())

        val started = SystemClock.elapsedRealtime()
        compose.waitUntil(25_000) { fixture.requests.count { it.string("path") in kanbanPaths } >= 2 }
        val elapsed = SystemClock.elapsedRealtime() - started
        val reads = fixture.requests.filter { it.string("path") in kanbanPaths }.map { it.string("path") }
        assertTrue("the entry must read both the board and the boards list",
            reads.contains("/api/plugins/kanban/board") && reads.contains("/api/plugins/kanban/boards"))
        assertTrue("the board read must not wait for the boards list; two serial 6 s reads take 12 s (took $elapsed ms)",
            elapsed < 10_000)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasContentDescription("Refresh board") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }

        // A manual refresh with saved cards is the same quiet screen while the read runs.
        fixture.restDelayMs = 3_000
        val before = fixture.requests.count { it.string("path") == "/api/plugins/kanban/board" }
        compose.onNode(hasContentDescription("Refresh board") and isEnabled()).performClick()
        compose.onNodeWithText("Saved card").assertIsDisplayed()
        assertTrue("refresh must not cover the saved board",
            compose.onAllNodes(loadingBar).fetchSemanticsNodes().isEmpty())
        compose.waitUntil(10_000) { fixture.requests.count { it.string("path") == "/api/plugins/kanban/board" } > before }
        fixture.restDelayMs = 0
    }
}
