package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.hermes.android.AppState
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.json
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.uiux.gaps.GapsOwner
import dev.hermes.android.uiux.gaps.stateFlowNamed
import dev.hermes.android.uiux.gaps.withClientlessVm
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Row 19: the History group follows Hermes' latest board counts, including when a run finishes. */
class RunningBoardHistoryUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun boards(running: Int) = json("boards" to JSONArray().put(json("slug" to "default", "name" to "Default",
        "counts" to json("running" to running))))

    private fun board(task: String = "task-1") = json("columns" to JSONArray().put(json("name" to "running",
        "tasks" to JSONArray().put(json("id" to task, "title" to "Synthetic task")))))

    /** U-H: a write that is no board leaves the running cards as they are; a new board document is read once more. */
    @Test fun otherWritesDoNotReadTheRunningCardsAgain() = withClientlessVm(compose) { vm ->
        val reads = AtomicInteger()
        fun counted(task: String) = object : JSONObject(board(task).toString()) {
            override fun optJSONArray(name: String?) = super.optJSONArray(name).also { if (name == "columns") reads.incrementAndGet() }
        }
        show(vm, counted("task-1"))
        compose.waitForIdle()
        val before = reads.get()
        repeat(10) { write -> compose.runOnIdle { vm.storeData("synthetic:$write", json("value" to write)) }; compose.waitForIdle() }
        assertEquals("reads of the running cards for 10 other writes", 0, reads.get() - before)
        compose.runOnIdle { vm.storeData(kanbanBoardKey("default"), counted("task-2")) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("running-now-row:kanban:default:task-2").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun runningBoardCardsFollowTheLatestBoardCounts() = withClientlessVm(compose) { vm ->
        show(vm, board())
        compose.onNodeWithTag("running-now-row:kanban:default:task-1").assertIsDisplayed()
        compose.runOnIdle { vm.storeData(KANBAN_BOARDS_KEY, boards(0)) }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("running-now-row:kanban:default:task-1").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("running-now-row:kanban:default:task-1").assertDoesNotExist()
        compose.onNodeWithTag("history-running-now").assertDoesNotExist()
    }

    private fun show(vm: BeaconViewModel, document: JSONObject) {
        compose.runOnIdle {
            vm.stateFlowNamed<AppState>("_ui").value = AppState(origin = GapsOwner.origin, owner = GapsOwner.owner, profile = GapsOwner.profile,
                chatProfile = GapsOwner.profile, authenticated = true, connected = false, loading = false, restoringSession = false,
                tab = "Chat", initialChatReady = true, showSessions = false)
            vm.storeData(KANBAN_BOARDS_KEY, boards(1))
            vm.storeData(kanbanBoardKey("default"), document)
        }
        compose.setContent {
            NativeLocalization("en") {
                BeaconTheme(dark = true) {
                    CompositionLocalProvider(LocalDensity provides Density(1f, 1f),
                        LocalWindowInfo provides testWindowInfo(360f, 720f, 1f), LocalPersistentNavigation provides true) {
                        Box(Modifier.requiredSize(360.dp, 720.dp)) { Surface(Modifier.fillMaxSize()) { SessionList(vm, Modifier.fillMaxSize()) } }
                    }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("running-now-row:kanban:default:task-1").fetchSemanticsNodes().isNotEmpty() }
    }
}
