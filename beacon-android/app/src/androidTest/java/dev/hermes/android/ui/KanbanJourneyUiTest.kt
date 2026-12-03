package dev.hermes.android.ui

import android.content.Context
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.rules.ActivityScenarioRule
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.*
import dev.hermes.android.core.*
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A synthetic Kanban board on the in-process fixture, created the way Hermes creates tasks (a new task lands in Ready), with the
 * app's saved sign-in, preferences, draft cache and Kanban hint set aside and put back afterwards. Shared by the design-129 tests.
 */
internal class KanbanBoardHarness(private val compose: AndroidComposeTestRule<ActivityScenarioRule<ComponentActivity>, ComponentActivity>) {
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()
    val posts = CopyOnWriteArrayList<JSONObject>()
    lateinit var hintKey: String
    val hints get() = app.getSharedPreferences(KANBAN_HINT_PREFS, Context.MODE_PRIVATE)

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>
    private fun field(vm: BeaconViewModel, name: String, value: Any?) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)

    /** [hints] = false leaves the hint store alone, so the capture test also runs against an app built before the hint existed. */
    fun run(seed: List<JSONObject> = emptyList(), hints: Boolean = true, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1") { "Explicit synthetic UI probe flag required" }
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val priorPreferences = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it[stringPreferencesKey("assistant_profile")] = "default"; it[stringPreferencesKey("assistant_name")] = "Beacon" } }
        val fixture = NativeExperienceFixture()
        fixture.boardTasks.clear()
        seed.forEach { fixture.boardTasks[it.getString("id")] = it }
        val client = BeaconClient(fixture.client.auth, null, fixture) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath == "/api/plugins/kanban/tasks" && request.method == "POST") {
                    val buffer = okio.Buffer(); request.body!!.writeTo(buffer)
                    val body = JSONObject(buffer.readUtf8()).also { posts += it }
                    // Hermes puts a new task with no parents straight into Ready.
                    val row = body.copy().put("id", "t_new_${posts.size}").put("status", "ready").put("priority", 0).apply { remove("idempotency_key") }
                    fixture.boardTasks[row.getString("id")] = row
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(JSONObject().put("task", row).toString().toResponseBody("application/json".toMediaType())).build()
                } else chain.proceed(request)
            }
            fixture.configureHttp(builder)
        }
        runBlocking { app.auth.persist(client.auth) }
        // An app built before the hint existed has no kanbanHintKey (the red run): leave the store alone and let the journey fail on what it shows.
        val key = if (hints) runCatching { kanbanHintKey(client.scope) }.getOrNull() else null
        val priorHint = key?.let { hintKey = it; (this.hints.contains(it) to this.hints.getBoolean(it, false)).also { _ -> this.hints.edit().remove(it).commit() } }
        val draftKind = "kanban-draft:default"
        val priorDraft = runBlocking { app.cache.read(fixture.scope, draftKind) }
        runBlocking { app.cache.delete(fixture.scope, draftKind) }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
                field(vm, "originGeneration", 100)
                field(vm, "client", client)
                flow<AppState>(vm, "_ui").value = AppState(origin = fixture.scope.origin, owner = fixture.scope.owner,
                    profile = fixture.scope.profile, chatProfile = fixture.scope.profile, authenticated = true, connected = true, restoringSession = false)
            }
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { store.clear(); client.closeNative(); fixture.client.closeNative() }
            runBlocking {
                app.auth.remove(client.auth.origin)
                app.preferences.updateData { priorPreferences }
                if (priorDraft == null) app.cache.delete(fixture.scope, draftKind) else app.cache.write(fixture.scope, draftKind, priorDraft, true)
            }
            priorHint?.let { (had, value) -> this.hints.edit().apply { if (had) putBoolean(hintKey, value) else remove(hintKey) }.commit() }
        }
    }
}

internal fun syntheticTask(id: String, title: String, status: String, assignee: String = "") =
    json("id" to id, "title" to title, "body" to "", "status" to status, "assignee" to assignee, "priority" to 0)

/** design-129 Phase A: the first-time Kanban journey, empty board -> first task for Beacon -> a move, and the hand-off from a task's menu. */
class KanbanJourneyUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val board = KanbanBoardHarness(compose)
    private fun await(timeoutMs: Long = 10_000, condition: () -> Boolean) = compose.waitUntil(timeoutMs, condition)
    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private val taskActions = hasContentDescription("Task actions") and hasClickAction()
    private val giveAction = hasText("Give to Beacon") and hasAnyAncestor(isPopup())
    private val undoAction = hasText("Undo") and hasAnyAncestor(hasTestTag("kanban-undo"))

    private fun menuFor(id: String) =
        compose.onNode(taskActions and hasAnyAncestor(hasTestTag("kanban-edit:$id"))).performClick()

    private fun NativeExperienceFixture.assignments(id: String) =
        requests.count { it.string("method") == "PATCH" && it.string("path").endsWith("/tasks/$id") }

    @Test fun anEmptyBoardExplainsItselfAndItsFirstStepsGiveBeaconATaskThenAMoveRetiresTheHint() = board.run { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { KanbanScreen(vm) } } }
        await { shown("kanban-empty") }
        compose.onNodeWithText("No tasks yet").assertIsDisplayed()
        compose.onNodeWithText("Tasks move across the board until they're done.").assertIsDisplayed()
        compose.onNodeWithTag("kanban-flow").assertIsDisplayed()
        for (step in listOf("Add a task", "Give to Beacon", "Beacon works on it")) compose.onNodeWithText(step).assertExists()
        // One way to add on the empty board: its own buttons, no floating button beside them.
        compose.onAllNodesWithTag("kanban-new-task").assertCountEquals(0)
        compose.onAllNodesWithText("Add task").assertCountEquals(1)
        await { compose.onAllNodes(hasTestTag("kanban-give-first") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-give-first").assertTextContains("Give Beacon a task").performClick()
        await(5_000) { shown("kanban-title") }
        compose.onNodeWithText("Bot profile: Beacon").assertExists()
        compose.onNodeWithTag("kanban-title").performTextInput("Plan the weekend trip")
        compose.onNodeWithText("Save").performClick()
        await { board.posts.size == 1 && compose.onAllNodesWithText("Plan the weekend trip").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("default", board.posts.single().string("assignee"))
        compose.runOnIdle { assertEquals("Task added", vm.ui.value.notice) }
        compose.onNodeWithTag("kanban-tab:ready").assertIsSelected()
        // Only the everyday columns while the others are empty.
        for (hidden in listOf("triage", "scheduled", "blocked", "review", "archived")) compose.onAllNodesWithTag("kanban-tab:$hidden").assertCountEquals(0)
        compose.onNodeWithText("Beacon").assertIsDisplayed()
        compose.onNodeWithTag("kanban-new-task").assertIsDisplayed()
        compose.onNodeWithTag("kanban-hint").assertIsDisplayed()
        compose.onNode(hasAnyAncestor(hasTestTag("kanban-hint")) and hasText("on a task to move it or give it to Beacon.", substring = true)).assertExists()

        compose.onAllNodes(taskActions).onFirst().performClick()
        compose.onAllNodes(hasText("Give to Beacon") and hasAnyAncestor(isPopup())).assertCountEquals(0)
        compose.onNode(hasText("Move to To do") and hasAnyAncestor(isPopup())).performClick()
        await(5_000) { fixture.boardTasks.values.single().string("status") == "todo" }
        compose.runOnIdle { assertEquals("Moved to To do", vm.ui.value.notice) }
        compose.onNodeWithTag("kanban-tab:todo").assertIsSelected()
        compose.onAllNodesWithTag("kanban-hint").assertCountEquals(0)
        assertTrue(board.hints.getBoolean(board.hintKey, false))
    }

    @Test fun theBoardFollowsATaskBeaconFinishesNamesItAndShowsItsResult() = board.run(listOf(syntheticTask("t_run", "Sort the photos", "ready", "default"))) { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { KanbanScreen(vm) } } }
        await { compose.onAllNodesWithText("Sort the photos").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-tab:ready").assertIsSelected()
        // The worker claims and finishes the task on Hermes; the open board reads it again by itself.
        fixture.boardTasks.getValue("t_run").put("status", "done").put("latest_summary", "Sorted 40 photos into 3 albums.")
        await(KANBAN_LIVE_POLL_MS * 2 + 5_000) { compose.onAllNodes(hasTestTag("kanban-tab:done") and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Sort the photos").assertIsDisplayed()
        compose.runOnIdle { assertEquals("Finished: Sort the photos", vm.ui.value.notice) }
        compose.onNodeWithTag("kanban-edit:t_run").performClick()
        await(5_000) { shown("kanban-result") }
        compose.onNode(hasText("Sorted 40 photos into 3 albums.") and hasAnyAncestor(hasTestTag("kanban-result")), useUnmergedTree = true).assertExists()
    }

    @Test fun aHandOffCutOffInsideItsUndoWindowIsNeverSentAndTheBoardShowsTheTaskUnassigned() = board.run(listOf(syntheticTask("t_cut", "Book the dentist", "todo"))) { vm, fixture ->
        var open by mutableStateOf(true)
        compose.setContent { NativeLocalization("en") { BeaconTheme { if (open) KanbanScreen(vm) } } }
        await { compose.onAllNodesWithText("Book the dentist").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(taskActions).onFirst().performClick()
        compose.onNode(hasText("Give to Beacon") and hasAnyAncestor(isPopup())).performClick()
        await(3_000) { compose.onAllNodesWithText("Given to Beacon").fetchSemanticsNodes().isNotEmpty() }
        // The process dies inside the window: the view model's work stops with it and nothing was saved as given.
        compose.runOnIdle { vm.viewModelScope.cancel(); open = false }
        Thread.sleep(KANBAN_GIVE_UNDO_MS + 1_500)
        assertEquals(0, fixture.requests.count { it.string("method") == "PATCH" && it.string("path").endsWith("/tasks/t_cut") })
        // Opened again, the board reads Hermes and says what is true: nobody has the task yet.
        compose.runOnIdle { open = true }
        await { compose.onAllNodesWithText("Book the dentist").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Unassigned").assertIsDisplayed()
        assertEquals("", fixture.boardTasks.getValue("t_cut").string("assignee"))
    }

    @Test fun aSecondCardHasItsOwnUndoWindowAfterTheFirstAssignmentSettles() = board.run(
        listOf(syntheticTask("t_first", "First synthetic task", "ready"), syntheticTask("t_second", "Second synthetic task", "ready")),
    ) { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { KanbanScreen(vm) } } }
        await { shown("kanban-edit:t_first") && shown("kanban-edit:t_second") }
        menuFor("t_first")
        compose.onNode(giveAction).performClick()
        compose.onNode(undoAction).assertIsDisplayed()
        menuFor("t_second")
        compose.onNode(giveAction).assertIsNotEnabled()
        assertEquals(0, fixture.assignments("t_second"))

        await(KANBAN_GIVE_UNDO_MS + 5_000) { fixture.assignments("t_first") == 1 && compose.onAllNodes(giveAction and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        await(3_000) { compose.onAllNodes(undoAction).fetchSemanticsNodes().isEmpty() }
        val secondTap = SystemClock.elapsedRealtime()
        compose.onNode(giveAction).assertIsEnabled().performClick()
        compose.onNode(undoAction).assertIsDisplayed()
        assertEquals(0, fixture.assignments("t_second"))
        await(KANBAN_GIVE_UNDO_MS + 5_000) { fixture.assignments("t_second") == 1 }
        assertTrue("The second assignment waited for its own full Undo window", SystemClock.elapsedRealtime() - secondTap >= KANBAN_GIVE_UNDO_MS)
        assertEquals(1, fixture.assignments("t_first"))
    }

    @Test fun aPendingAssignmentSurvivesRefreshAndReopeningAndAppliesItsReceipt() = board.run(
        listOf(syntheticTask("t_open", "Check the labels", "ready")),
    ) { vm, fixture ->
        var open by mutableStateOf(true)
        val refresh = hasContentDescription("Refresh board") and isEnabled()
        fun boardReads() = fixture.requests.count { it.string("path") == "/api/plugins/kanban/board" }
        compose.setContent { NativeLocalization("en") { BeaconTheme { if (open) KanbanScreen(vm) } } }
        await { shown("kanban-edit:t_open") && compose.onAllNodes(refresh).fetchSemanticsNodes().isNotEmpty() }
        menuFor("t_open")
        compose.onNode(giveAction).performClick()
        compose.onNode(undoAction).assertIsDisplayed()

        val beforeRefresh = boardReads()
        compose.onNode(refresh).performClick()
        await { boardReads() > beforeRefresh && compose.onAllNodes(refresh).fetchSemanticsNodes().isNotEmpty() }
        val afterRefresh = compose.onAllNodesWithText("Beacon").fetchSemanticsNodes().isNotEmpty()
        assertEquals(0, fixture.assignments("t_open"))

        compose.runOnIdle { open = false }
        await { !shown("kanban-screen") }
        val beforeReopen = boardReads()
        compose.runOnIdle { open = true }
        await { boardReads() > beforeReopen && compose.onAllNodes(refresh).fetchSemanticsNodes().isNotEmpty() }
        val afterReopen = compose.onAllNodesWithText("Beacon").fetchSemanticsNodes().isNotEmpty()
        val reopenedUndo = compose.onAllNodes(undoAction).fetchSemanticsNodes().isNotEmpty()
        assertTrue("Pending hand-off after refresh=$afterRefresh, after reopen=$afterReopen, reopened Undo=$reopenedUndo",
            afterRefresh && afterReopen && reopenedUndo)
        assertEquals(0, fixture.assignments("t_open"))

        // The receipt's fresh task fields reach the reopened board without another read.
        fixture.boardTasks.getValue("t_open").put("title", "Review the labels")
        await(KANBAN_GIVE_UNDO_MS + 3_000) { compose.onAllNodesWithText("Review the labels").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, fixture.assignments("t_open"))
        compose.onNodeWithText("Beacon").assertIsDisplayed()
    }

    @Test fun aTaskGoesToBeaconFromItsMenuAndADismissedHintStaysAwayForThisProfile() = board.run(listOf(syntheticTask("t_seed", "Water the plants", "todo"))) { vm, fixture ->
        var open by mutableStateOf(true)
        compose.setContent { NativeLocalization("en") { BeaconTheme { if (open) KanbanScreen(vm) } } }
        await { compose.onAllNodesWithText("Water the plants").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Unassigned").assertIsDisplayed()
        compose.onNodeWithTag("kanban-hint-dismiss").performClick()
        compose.onAllNodesWithTag("kanban-hint").assertCountEquals(0)
        assertTrue(board.hints.getBoolean(board.hintKey, false))
        compose.runOnIdle { open = false }
        compose.runOnIdle { open = true }
        await { compose.onAllNodesWithText("Water the plants").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("kanban-hint").assertCountEquals(0)

        fun patches() = fixture.requests.count { it.string("method") == "PATCH" && it.string("path").endsWith("/tasks/t_seed") }
        fun giveToBeacon() {
            compose.onAllNodes(taskActions).onFirst().performClick()
            compose.onNode(hasText("Give to Beacon") and hasAnyAncestor(isPopup())).performClick()
        }
        // Undo inside the window: the card shows Beacon at once, goes back, and Hermes never hears of it.
        giveToBeacon()
        await(3_000) { compose.onAllNodesWithText("Given to Beacon").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Beacon").assertIsDisplayed()
        compose.onNode(hasText("Undo") and hasAnyAncestor(hasTestTag("kanban-undo"))).performClick()
        await(3_000) { compose.onAllNodesWithText("Unassigned").fetchSemanticsNodes().isNotEmpty() }
        Thread.sleep(KANBAN_GIVE_UNDO_MS + 1_500)
        compose.waitForIdle()
        assertEquals(0, patches())
        assertEquals("", fixture.boardTasks.getValue("t_seed").string("assignee"))
        compose.onNodeWithText("Unassigned").assertIsDisplayed()
        // Left alone, the hand-off is sent once the window has passed, and only the assignee changes.
        giveToBeacon()
        assertEquals("nothing is sent while Undo is offered", 0, patches())
        await(KANBAN_GIVE_UNDO_MS + 5_000) { fixture.boardTasks.getValue("t_seed").string("assignee") == "default" }
        assertEquals(1, patches())
        val patch = fixture.requests.last { it.string("method") == "PATCH" && it.string("path").endsWith("/tasks/t_seed") }
        assertEquals(setOf("assignee"), patch.getJSONObject("body").keys().asSequence().toSet())
        await(3_000) { compose.onAllNodesWithText("Given to Beacon").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Beacon").assertIsDisplayed()
    }
}
