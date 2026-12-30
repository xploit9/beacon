package dev.hermes.android.ui

import android.content.Context
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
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

/** The board that has column tabs is the folded one; a wide window draws the columns side by side, so a case that names a tab takes a folded width there. */
@Composable internal fun FoldedBoard(content: @Composable () -> Unit) {
    if (currentWindowClasses().width != WindowWidth.Expanded) content()
    else CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(400f, currentWindowHeightDp())) {
        Box(Modifier.width(400.dp).fillMaxHeight()) { content() }
    }
}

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

    /** Row 366: a card shows its assignee as an avatar that says the name, never the name in words. */
    private fun assigneeShown(name: String) {
        compose.onNode(hasTestTag("chat-avatar") and hasContentDescription(name), useUnmergedTree = true).assertIsDisplayed()
        compose.onAllNodesWithText(name).assertCountEquals(0)
    }

    @Test fun aCardSaysItsAssigneeByAvatarAndItsAgeInTheAppsLanguage() = board.run(
        listOf(syntheticTask("t_old", "Renew the passport", "todo", "default").put("age", json("created_age_seconds" to 4 * 86_400))),
    ) { vm, _ ->
        compose.setContent { NativeLocalization("de") { BeaconTheme { KanbanScreen(vm) } } }
        await { compose.onAllNodesWithText("Renew the passport").fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodes(hasContentDescription("Beacon"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.assertReadingStops("Board with an assigned task")
        assigneeShown("Beacon")
        compose.onNodeWithTag("kanban-stale", useUnmergedTree = true).assertTextEquals("4 T")
    }

    /** Row 367: the ghost card hops once and rests in Done; with animations off it is in Done from the first frame. */
    @Test fun theGhostCardHopsOnceAndStartsInDoneWithAnimationsOff() {
        var motion by mutableStateOf(true)
        var shownGhost by mutableStateOf(0)
        fun done() = compose.onAllNodesWithTag("kanban-ghost-done", useUnmergedTree = true)
        compose.mainClock.autoAdvance = false
        compose.setContent { BeaconTheme { key(shownGhost) { MotionTierProvider(motion) { KanbanGhostCard() } } } }
        compose.mainClock.advanceTimeByFrame()
        done().assertCountEquals(0)
        compose.mainClock.advanceTimeBy(10_000)
        done().assertCountEquals(1)
        // It rests there: no second hop.
        compose.mainClock.advanceTimeBy(10_000)
        done().assertCountEquals(1)
        compose.runOnUiThread { motion = false; shownGhost++ }
        compose.mainClock.advanceTimeByFrame()
        compose.mainClock.advanceTimeByFrame()
        done().assertCountEquals(1)
    }

    /** Row 367: left in the middle of its hop, the ghost card comes back at rest in Done, never running for good. */
    @Test fun aGhostCardLeftInMidHopComesBackAtRest() {
        val restore = StateRestorationTester(compose)
        compose.mainClock.autoAdvance = false
        restore.setContent { BeaconTheme { MotionTierProvider(true) { KanbanGhostCard() } } }
        compose.mainClock.advanceTimeBy(100)
        compose.onNodeWithTag("kanban-ghost-done", useUnmergedTree = true).assertDoesNotExist()
        restore.emulateSavedInstanceStateRestore()
        compose.mainClock.advanceTimeBy(5_000)
        compose.onNodeWithTag("kanban-ghost-done", useUnmergedTree = true).assertExists()
    }

    @Test fun anEmptyBoardExplainsItselfAndItsFirstStepsGiveBeaconATaskThenAMoveRetiresTheHint() = board.run { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { FoldedBoard { KanbanScreen(vm) } } } }
        await { shown("kanban-empty") }
        compose.onNodeWithText("No tasks yet").assertIsDisplayed()
        compose.onNodeWithTag("kanban-flow").assertIsDisplayed()
        // Row 366: the board shows the move instead of explaining it, with a ghost card that rests in Done.
        compose.onNodeWithTag("kanban-ghost").assertExists()
        // One bottom-end create button opens the two first steps: add a task, or give it to Beacon.
        compose.onNodeWithTag("kanban-new-task").assertIsDisplayed().assertContentDescriptionContains("Add task")
        compose.onAllNodesWithContentDescription("Add task").assertCountEquals(1)
        compose.onNodeWithTag("kanban-new-task").performClick()
        await { compose.onAllNodes(hasTestTag("kanban-give-first") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-add-first").assertTextContains("Add task")
        compose.onNodeWithTag("kanban-give-first").assertTextContains("Give Beacon a task").performClick()
        await(5_000) { shown("kanban-title") }
        compose.onNodeWithText("Bot profile: Beacon").assertExists()
        compose.onNodeWithTag("kanban-title").performTextInput("Plan the weekend trip")
        compose.onNodeWithText("Save").performClick()
        await { board.posts.size == 1 && compose.onAllNodesWithText("Plan the weekend trip").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("default", board.posts.single().string("assignee"))
        // The board is the confirmation: a created task shows in Ready and no notice is invented for it.
        compose.runOnIdle { assertEquals("", vm.ui.value.notice) }
        compose.onNodeWithTag("kanban-tab:ready").assertIsSelected()
        // Only the everyday columns while the others are empty.
        for (hidden in listOf("triage", "scheduled", "blocked", "review", "archived")) compose.onAllNodesWithTag("kanban-tab:$hidden").assertCountEquals(0)
        assigneeShown("Beacon")
        compose.onNodeWithTag("kanban-new-task").assertIsDisplayed()
        compose.onNodeWithTag("kanban-hint").assertIsDisplayed()
        compose.onNode(hasAnyAncestor(hasTestTag("kanban-hint")) and hasText("on a task to move it or give it to Beacon.", substring = true)).assertExists()

        compose.onAllNodes(taskActions).onFirst().performClick()
        compose.onAllNodes(hasText("Give to Beacon") and hasAnyAncestor(isPopup())).assertCountEquals(0)
        compose.onNode(hasText("Move to To do") and hasAnyAncestor(isPopup())).performClick()
        await(5_000) { fixture.boardTasks.values.single().string("status") == "todo" }
        // The move shows as the column: the board switches to To do and no notice is invented for it.
        compose.runOnIdle { assertEquals("", vm.ui.value.notice) }
        compose.onNodeWithTag("kanban-tab:todo").assertIsSelected()
        compose.onAllNodesWithTag("kanban-hint").assertCountEquals(0)
        assertTrue(board.hints.getBoolean(board.hintKey, false))
    }

    @Test fun theBoardFollowsATaskBeaconFinishesNamesItAndShowsItsResult() = board.run(listOf(syntheticTask("t_run", "Sort the photos", "ready", "default"))) { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { FoldedBoard { KanbanScreen(vm) } } } }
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

    /**
     * Row 295, M1 and S4: the line drops inside the Undo window. The card goes back and the board says so under the app's offline bar, still after the
     * reconnect's own read and after another task moved. Retry gives the same task again.
     */
    @Test fun aHandOffTheLostLineTookIsSaidUnderTheBarAndRetryGivesItAgain() = board.run(
        listOf(syntheticTask("t_lost", "Pay the invoice", "todo"), syntheticTask("t_other", "Water the plants", "todo")),
    ) { vm, fixture ->
        val words = "Couldn't give Pay the invoice to Beacon"
        var open by mutableStateOf(true)
        var bar by mutableStateOf(false)
        fun said() = compose.onAllNodesWithText(words).fetchSemanticsNodes().isNotEmpty()
        fun boardReads() = fixture.requests.count { it.string("path") == "/api/plugins/kanban/board" }
        compose.setContent { NativeLocalization("en") { BeaconTheme { CompositionLocalProvider(LocalOfflineBannerShown provides bar) { if (open) KanbanScreen(vm) } } } }
        await { shown("kanban-edit:t_lost") }
        menuFor("t_lost")
        compose.onNode(giveAction).performClick()
        compose.onNode(undoAction).assertIsDisplayed()
        fixture.refuseConnection = true
        compose.runOnIdle { bar = true }
        // Both apps put the card back; only then is it decided whether the board says why.
        await(KANBAN_GIVE_UNDO_MS + 10_000) { compose.onAllNodes(undoAction).fetchSemanticsNodes().isEmpty() && compose.onAllNodesWithText("Unassigned").fetchSemanticsNodes().size == 2 }
        compose.waitForIdle()
        assertTrue("said while the bar stands", said())
        // The line is back: the board is read again by itself, as a new connection or a reopened board does.
        fixture.refuseConnection = false
        compose.runOnIdle { bar = false; open = false }
        await { !shown("kanban-screen") }
        val before = boardReads()
        compose.runOnIdle { open = true }
        await { boardReads() > before && compose.onAllNodes(hasContentDescription("Refresh board") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertTrue("still said after the reconnect", said())
        assertEquals("", fixture.boardTasks.getValue("t_lost").string("assignee"))
        compose.onNodeWithTag("kanban-new-task").assertIsDisplayed()
        menuFor("t_other")
        compose.onNode(hasText("Move to Ready") and hasAnyAncestor(isPopup())).performClick()
        await { fixture.boardTasks.getValue("t_other").string("status") == "ready" }
        compose.waitForIdle()
        assertTrue("still said after another task moved", said())
        compose.onNodeWithTag("kanban-give-again:t_lost").performClick()
        await(3_000) { !said() && compose.onAllNodes(undoAction).fetchSemanticsNodes().isNotEmpty() }
        await(KANBAN_GIVE_UNDO_MS + 5_000) { fixture.boardTasks.getValue("t_lost").string("assignee") == "default" }
        compose.waitForIdle()
        assertFalse("taken: nothing left to say", said())
    }

    @Test fun aHandOffHermesTookWithItsAnswerLostShowsAsTakenByItself() = board.run(listOf(syntheticTask("t_lost", "Pay the invoice", "todo"))) { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { KanbanScreen(vm) } } }
        await { shown("kanban-edit:t_lost") }
        menuFor("t_lost")
        fun boardReads() = fixture.requests.count { it.string("path") == "/api/plugins/kanban/board" }
        val before = boardReads()
        fixture.dropNextTaskAnswer = true
        compose.onNode(giveAction).performClick()
        await(KANBAN_GIVE_UNDO_MS + 10_000) { !fixture.dropNextTaskAnswer && boardReads() > before && !shown("kanban-give-again:t_lost") && !compose.onAllNodes(hasText("Unassigned")).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assigneeShown("Beacon")
        assertEquals(1, fixture.assignments("t_lost"))
    }

    /** Audit 6: a hand-off that still waits must not have the board read again over a refusal the owner is reading. */
    @Test fun aRefusedDeleteKeepsItsReasonWhileALostHandOffStands() = board.run(
        listOf(syntheticTask("t_lost", "Pay the invoice", "todo"), syntheticTask("t_kept", "Old errand", "todo")),
    ) { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { KanbanScreen(vm) } } }
        await { shown("kanban-edit:t_kept") }
        menuFor("t_lost")
        compose.onNode(giveAction).performClick()
        fixture.refuseConnection = true
        await(KANBAN_GIVE_UNDO_MS + 10_000) { shown("kanban-give-again:t_lost") }
        fixture.refuseConnection = false
        menuFor("t_kept")
        compose.onNode(hasText("Delete") and hasAnyAncestor(isPopup())).performClick()
        fixture.refuseNextTaskDelete = true
        val confirm = hasText("Delete") and hasClickAction() and hasAnyAncestor(isDialog())
        compose.onNode(confirm).performClick()
        await { !fixture.refuseNextTaskDelete && compose.onAllNodes(confirm and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNode(hasText("Couldn't update this task. Refresh the board and try again.") and hasAnyAncestor(isDialog())).assertIsDisplayed()
    }

    @Test fun theOwnersOwnRefreshPutsALostHandOffAway() = board.run(listOf(syntheticTask("t_lost", "Pay the invoice", "todo"))) { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { KanbanScreen(vm) } } }
        await { shown("kanban-edit:t_lost") }
        menuFor("t_lost")
        compose.onNode(giveAction).performClick()
        fixture.refuseConnection = true
        await(KANBAN_GIVE_UNDO_MS + 10_000) { shown("kanban-give-again:t_lost") }
        fixture.refuseConnection = false
        // The lost line starts a board read of its own, which holds the button: a tap on it then does nothing.
        compose.waitForIdle()
        await { compose.onAllNodes(hasContentDescription("Refresh board") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Refresh board").performClick()
        await { !shown("kanban-give-again:t_lost") }
        assertEquals("", fixture.boardTasks.getValue("t_lost").string("assignee"))
    }

    /** Row 295, S3 and S5: a board picked while the line is down was never read. It is not called empty, and it is read when the line is back. */
    @Test fun aBoardThatCouldNotBeReadIsNotCalledEmptyAndIsReadWhenTheLineIsBack() = board.run(
        listOf(syntheticTask("t_home", "Water the plants", "todo").put("_board", "default"), syntheticTask("t_work", "Send the report", "todo").put("_board", "work")),
    ) { vm, fixture ->
        var bar by mutableStateOf(false)
        compose.setContent { NativeLocalization("en") { BeaconTheme { CompositionLocalProvider(LocalOfflineBannerShown provides bar) { FoldedBoard { KanbanScreen(vm) } } } } }
        await { shown("kanban-edit:t_home") }
        fixture.refuseConnection = true
        compose.runOnIdle { bar = true }
        compose.onNodeWithText("Personal").performClick()
        compose.onNode(hasText("Work") and hasAnyAncestor(isPopup())).performClick()
        // The read has failed: the columns stand without the first read's placeholder.
        await { shown("kanban-tab:todo") && !shown("kanban-skeleton") && !shown("kanban-edit:t_home") }
        compose.waitForIdle()
        compose.onAllNodesWithText("No tasks here").assertCountEquals(0)
        compose.onNodeWithText("Couldn't load").assertIsDisplayed()
        compose.onAllNodesWithTag("kanban-retry").assertCountEquals(0)
        fixture.refuseConnection = false
        compose.runOnIdle { bar = false }
        await { shown("kanban-edit:t_work") }
    }

    /** Finding 47: Refresh used to repeat "no longer available" on a board archived on the computer; only leaving the page helped. */
    @Test fun aRefreshOfABoardArchivedOnTheComputerGoesOnWithAnotherAndKeepsTheDraft() = board.run(
        listOf(syntheticTask("t_home", "Water the plants", "todo").put("_board", "default"), syntheticTask("t_work", "Send the report", "todo").put("_board", "work")),
    ) { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { FoldedBoard { KanbanScreen(vm) } } } }
        await { shown("kanban-edit:t_home") }
        compose.onNodeWithText("Personal").performClick()
        compose.onNode(hasText("Work") and hasAnyAncestor(isPopup())).performClick()
        await { shown("kanban-edit:t_work") }
        compose.onNodeWithTag("kanban-new-task").performClick()
        await(5_000) { compose.onAllNodes(hasText("Add task") and hasAnyAncestor(isPopup())).fetchSemanticsNodes().isNotEmpty() || shown("kanban-title") }
        if (!shown("kanban-title")) compose.onNode(hasText("Add task") and hasAnyAncestor(isPopup())).performClick()
        await(5_000) { shown("kanban-title") }
        compose.onNodeWithTag("kanban-title").performTextInput("Oil the hinge")
        compose.onNodeWithText("Keep draft").performClick()
        await(5_000) { !shown("kanban-title") }

        fixture.archivedBoard = "work"
        await { compose.onAllNodes(hasContentDescription("Refresh board") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Refresh board").performClick()
        await { shown("kanban-edit:t_home") && !shown("kanban-edit:t_work") }

        await { compose.onAllNodesWithText("Continue saved task draft").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Continue saved task draft").performClick()
        await(5_000) { shown("kanban-title") }
        compose.onNodeWithTag("kanban-title").assertTextContains("Oil the hinge")
        compose.onNodeWithText("That board is gone.").assertIsDisplayed()
        compose.onNodeWithTag("kanban-discard").performClick()
        await(5_000) { compose.onAllNodesWithText("Continue saved task draft").fetchSemanticsNodes().isEmpty() }
    }

    /** Audit 179: Save on a task whose board went away closed the editor and left the page on the dead board. */
    @Test fun savingAnUnchangedTaskOfAnArchivedBoardGoesOnWithAnother() = board.run(
        listOf(syntheticTask("t_home", "Water the plants", "todo").put("_board", "default"), syntheticTask("t_work", "Send the report", "todo").put("_board", "work")),
    ) { vm, fixture ->
        compose.setContent { NativeLocalization("en") { BeaconTheme { FoldedBoard { KanbanScreen(vm) } } } }
        await { shown("kanban-edit:t_home") }
        compose.onNodeWithText("Personal").performClick()
        compose.onNode(hasText("Work") and hasAnyAncestor(isPopup())).performClick()
        await { shown("kanban-edit:t_work") }
        compose.onNodeWithTag("kanban-edit:t_work").performClick()
        await(5_000) { shown("kanban-title") }

        fixture.archivedBoard = "work"
        compose.onNodeWithText("Save").performClick()
        await { !shown("kanban-title") && shown("kanban-edit:t_home") && !shown("kanban-edit:t_work") }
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

    /**
     * A hand-off that is still waiting survives a refresh and a close-and-reopen, and it reaches Hermes exactly once. Undo is offered
     * for real seconds (`KANBAN_GIVE_UNDO_MS`), so a slow emulator can let the window run out mid-journey: every claim is read from the
     * state, and the clock decides whether the waiting claims are still owed (Root review, 15 Dec: fix the test, not the window).
     */
    @Test fun aPendingAssignmentSurvivesRefreshAndReopeningAndAppliesItsReceipt() = board.run(
        listOf(syntheticTask("t_open", "Check the labels", "ready")),
    ) { vm, fixture ->
        var open by mutableStateOf(true)
        val refresh = hasContentDescription("Refresh board") and isEnabled()
        fun boardReads() = fixture.requests.count { it.string("path") == "/api/plugins/kanban/board" }
        fun undoOffered() = compose.onAllNodes(undoAction).fetchSemanticsNodes().isNotEmpty()
        var gaveAt = SystemClock.elapsedRealtime()
        // Once the window has run out the send is the app's correct move, so only its count is left to assert there.
        fun assertNothingSentWhileWaiting(stage: String) {
            if (SystemClock.elapsedRealtime() - gaveAt >= KANBAN_GIVE_UNDO_MS) return
            assertTrue("$stage: Undo is still offered inside its ${KANBAN_GIVE_UNDO_MS} ms window", undoOffered())
            assertEquals("$stage: nothing reaches Hermes while Undo is offered", 0, fixture.assignments("t_open"))
        }
        compose.setContent { NativeLocalization("en") { BeaconTheme { if (open) KanbanScreen(vm) } } }
        await { shown("kanban-edit:t_open") && compose.onAllNodes(refresh).fetchSemanticsNodes().isNotEmpty() }
        menuFor("t_open")
        compose.onNode(giveAction).performClick()
        gaveAt = SystemClock.elapsedRealtime()
        compose.onNode(undoAction).assertIsDisplayed()
        assertNothingSentWhileWaiting("the give")

        val beforeRefresh = boardReads()
        compose.onNode(refresh).performClick()
        await { boardReads() > beforeRefresh && compose.onAllNodes(refresh).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("the hand-off holds the card after a refresh", compose.onAllNodes(hasTestTag("chat-avatar") and hasContentDescription("Beacon"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertNothingSentWhileWaiting("the refresh")

        compose.runOnIdle { open = false }
        await { !shown("kanban-screen") }
        val beforeReopen = boardReads()
        compose.runOnIdle { open = true }
        await { boardReads() > beforeReopen && compose.onAllNodes(refresh).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("the hand-off holds the card after a close and a reopen", compose.onAllNodes(hasTestTag("chat-avatar") and hasContentDescription("Beacon"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertNothingSentWhileWaiting("the reopen")

        // The receipt's own task fields reach the reopened board without another read, whenever the hand-off is still waiting to send.
        fixture.boardTasks.getValue("t_open").put("title", "Review the labels")
        val changedWhileWaiting = fixture.assignments("t_open") == 0
        await(KANBAN_GIVE_UNDO_MS + 3_000) { fixture.assignments("t_open") == 1 && compose.onAllNodes(undoAction).fetchSemanticsNodes().isEmpty() }
        if (changedWhileWaiting) await(5_000) { compose.onAllNodesWithText("Review the labels").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the hand-off reaches Hermes once", 1, fixture.assignments("t_open"))
        assigneeShown("Beacon")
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
        assigneeShown("Beacon")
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
        assigneeShown("Beacon")
    }
}
