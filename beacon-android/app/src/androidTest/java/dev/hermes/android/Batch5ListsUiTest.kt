package dev.hermes.android

import androidx.test.espresso.Espresso
import androidx.compose.ui.graphics.asAndroidBitmap
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.data.changeBox
import dev.hermes.android.data.claimQueued
import dev.hermes.android.data.draftKind
import dev.hermes.android.push.SavedOutbox
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.ATTACHMENT_REFUSED_LINE
import dev.hermes.android.data.NativeAuthExpiredException
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.ui.FoldedBoard
import dev.hermes.android.ui.KANBAN_FOLLOW_POLL_MS
import dev.hermes.android.ui.KANBAN_FOLLOW_LOG_TAIL_BYTES
import dev.hermes.android.ui.KanbanScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeProjectsScreen
import dev.hermes.android.ui.NativeWindowLayout
import dev.hermes.android.ui.SidebarNavigation
import dev.hermes.android.ui.ThreadSchedulesSheet
import dev.hermes.android.ui.assertReadingStops
import dev.hermes.android.ui.reloadScheduleRun
import dev.hermes.android.ui.thumbnailSampleSize
import dev.hermes.android.ui.thumbnailStorageBytes
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Rows 111, 113, 242 and 116 UI plus the thumbnail cache regression: real controls over synthetic fixture data only. */
class Batch5ListsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(
        prepare: (BeaconViewModel, NativeExperienceFixture) -> Unit = { _, _ -> },
        content: @Composable (BeaconViewModel, NativeExperienceFixture) -> Unit = { vm, _ -> BeaconRoot(vm) },
        widthDp: Int = 0,
        canonical: Boolean = false,
        restoration: StateRestorationTester? = null,
        rebindContent: ((() -> Unit) -> Unit)? = null,
        block: (BeaconViewModel, NativeExperienceFixture) -> Unit,
    ) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}").apply { canonicalAuthority = canonical }
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit {
                    it[stringPreferencesKey("origin")] = ""
                    it[booleanPreferencesKey("setup_complete")] = true
                    it[booleanPreferencesKey("setup_active")] = false
                }
                app.auth.persist(fixture.client.auth)
                dev.hermes.android.data.HermesReach.answered(fixture.scope.origin)
                app.readTranslations("en")
            }
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
            compose.runOnUiThread {
                constructed = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            val vm = constructed!!
            page = { vm.ui.value.run { "profile=$profile tab=$tab/$morePage/$tasksTab bots=$botModeEnabled switching=$botModeSwitching connected=$connected notice=$notice error=$error" } +
                " asked=${vm.data.value[dev.hermes.android.ui.SCHEDULE_ASKED_KEY]} crons=${vm.data.value["crons"].toString().take(500)}" +
                " requests=${fixture.requests.takeLast(12).map { it.optString("method") + " " + it.optString("path") }}" }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile,
                    tab = "Chat", authenticated = true, connected = true, restoringSession = false, setupComplete = true, initialChatReady = true)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") })
                vm.storeData("profile-settings", json("send_key" to "enter"))
                prepare(vm, fixture)
            }
            val draw: @Composable () -> Unit = {
                val baseDensity = LocalDensity.current
                val windowWidthPx = LocalWindowInfo.current.containerSize.width.takeIf { it > 0 }
                    ?: compose.activity.resources.displayMetrics.widthPixels
                val density = Density(if (widthDp > 0) windowWidthPx.toFloat() / widthDp else baseDensity.density, 1f)
                CompositionLocalProvider(LocalDensity provides density) {
                    NativeLocalization("en") { BeaconTheme {
                        NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { content(vm, fixture) } }
                    } }
                }
            }
            val bind = { if (restoration == null) compose.setContent(draw) else restoration.setContent(draw) }
            bind()
            rebindContent?.invoke(bind)
            compose.waitForIdle()
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            HermesReach.answered(fixture.scope.origin)
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }

    private var page: () -> String = { "" }
    private fun await(condition: () -> Boolean) = try { compose.waitUntil(20_000, condition) } catch (e: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError(page(), e) }

    private fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command),
    ).use { it.readBytes().decodeToString().trim() }

    private val pictureDark = androidx.compose.runtime.mutableStateOf(false)
    private val pictureLanguage = androidx.compose.runtime.mutableStateOf("en")

    /** The app in the theme and language [pictures] asks for. */
    private val pictured: @Composable (BeaconViewModel, NativeExperienceFixture) -> Unit = { vm, _ ->
        CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides
            if (pictureLanguage.value == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr) {
            NativeLocalization(pictureLanguage.value) { BeaconTheme(pictureDark.value) { BeaconRoot(vm) } }
        }
    }

    /** The screen with the frame this test set: a first shot can still hold the one before it (as in AliveListsShotsTest). */
    private fun screen(): Bitmap {
        val automation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
        fun shot(): Bitmap {
            compose.waitForIdle()
            automation.waitForIdle(400, 4000)
            return requireNotNull(automation.takeScreenshot())
        }
        shot().recycle()
        Thread.sleep(250)
        return shot()
    }

    /** The screen as it is, light, dark and in Arabic, kept on the device as [name]-*.png with the window's width. */
    private fun pictures(name: String, reopen: () -> Unit = {}) {
        runBlocking { app.readTranslations("ar") }
        for ((mode, dark, language) in listOf(Triple("light", false, "en"), Triple("dark", true, "en"), Triple("ar", false, "ar"))) {
            compose.runOnIdle { pictureDark.value = dark; pictureLanguage.value = language }
            compose.waitForIdle()
            reopen()
            val shot = screen()
            val width = compose.activity.resources.configuration.screenWidthDp
            java.io.File(requireNotNull(app.getExternalFilesDir(null)), "$name-$mode-${width}dp.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
        compose.runOnIdle { pictureDark.value = false; pictureLanguage.value = "en" }
        compose.waitForIdle()
    }

    private fun openTaskMenu(id: String) {
        compose.onNode(hasContentDescription("Task actions") and hasClickAction() and hasAnyAncestor(hasTestTag("kanban-edit:$id"))).performClick()
    }

    /** Opens a task's page from its menu. Only here an answer comes back on its own thread, and one that lands while the page is first drawn is not seen: Hermes answers once the page stands. */
    private fun openTaskDetail(fixture: NativeExperienceFixture, id: String) {
        val drawn = java.util.concurrent.CountDownLatch(1)
        fixture.beforeTaskDetail = { drawn.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        openTaskMenu(id)
        compose.onNodeWithTag("kanban-task-details:$id").performClick()
        compose.onNodeWithTag("kanban-detail-summary").assertExists()   // the task itself, before Hermes answers
        drawn.countDown()
    }

    private fun dragCardTo(cardTag: String, targetTag: String) {
        val card = compose.onNodeWithTag(cardTag).fetchSemanticsNode().boundsInRoot
        val target = compose.onNodeWithTag(targetTag).fetchSemanticsNode().boundsInRoot
        val delta = target.center - card.center
        compose.onNodeWithTag(cardTag).performTouchInput {
            down(center)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 150L)
            moveTo(center + delta)
            advanceEventTime(120L)
            up()
        }
    }

    private fun visibleKanbanCardTags(): List<String> = compose.onAllNodes(SemanticsMatcher("visible Kanban card") { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("kanban-edit:") == true
    }).fetchSemanticsNodes().mapNotNull { node ->
        node.config.getOrNull(SemanticsProperties.TestTag)?.removePrefix("kanban-edit:")
    }

    /** Row 295, F6: a refused refresh says so once above the saved projects, never in their place. */
    @Test fun aRefusedRefreshKeepsTheSavedProjectsOnScreen() = withFixture(content = { vm, _ -> NativeProjectsScreen(vm) }) { vm, fixture ->
        val line = "Hermes is reconnecting. Try again in a moment."
        await { compose.onAllNodesWithTag("project-row:p_project_a").fetchSemanticsNodes().isNotEmpty() }
        val bar = vm.ui.value.error
        fixture.cue = { asked -> if (asked == "projects.list") 502 to json("detail" to "Synthetic refusal") else null }
        compose.runOnIdle { vm.loadNativeProjects(force = true) }
        await { compose.onAllNodesWithTag("projects-retry").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText(line).assertCountEquals(1)
        compose.onNodeWithTag("project-row:p_project_a").assertExists()
        assertEquals("The app-wide bar does not repeat it", bar, vm.ui.value.error)
        fixture.cue = null
        compose.onNodeWithTag("projects-retry").performClick()
        await { compose.onAllNodesWithTag("projects-retry").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("project-row:p_project_a").assertExists()
        // An empty list that was saved says nothing about now.
        compose.runOnIdle { vm.storeData("native-projects", json("projects" to JSONArray(), "_error" to "Synthetic refusal")) }
        await { compose.onAllNodesWithTag("projects-retry").fetchSemanticsNodes().size == 1 }
        compose.onAllNodesWithText("Your projects").assertCountEquals(0)
        // Retry asks Hermes, also right after a good read.
        compose.onNodeWithTag("projects-retry").performClick()
        await { compose.onAllNodesWithTag("project-row:p_project_a").fetchSemanticsNodes().isNotEmpty() }
    }

    /** Row 295: a thread's scheduled posts stay under the line of a failed refresh; with nothing saved the line stands alone. */
    @Test fun aFailedRefreshKeepsAThreadsScheduledPosts() = withFixture(
        prepare = { _, fixture -> fixture.jobs.getValue("task-a").put("deliver", "phone:chat-a") },
        content = { vm, _ -> ThreadSchedulesSheet(vm, "chat-a", "Travel planning") {} },
    ) { vm, _ ->
        fun posts() = compose.onAllNodesWithText("Morning summary").fetchSemanticsNodes().size
        await { posts() == 1 }
        val failed = JSONObject(vm.data.value.getValue("crons").toString()).put("_error", "Synthetic refusal")
        compose.runOnIdle { vm.storeData("crons", failed) }
        await { compose.onAllNodesWithTag("thread-schedules-retry").fetchSemanticsNodes().size == 1 }
        assertEquals("The saved post stays", 1, posts())
        compose.onNodeWithTag("thread-schedules-retry").performClick()
        await { compose.onAllNodesWithTag("thread-schedules-retry").fetchSemanticsNodes().isEmpty() }
        assertEquals(1, posts())
        // Nothing saved, and a saved list without a post for this thread: neither knows that nothing posts here.
        for (saved in listOf(json(), json("jobs" to JSONArray()))) {
            compose.runOnIdle { vm.storeData("crons", saved.put("_error", "Synthetic refusal")) }
            await { posts() == 0 && compose.onAllNodesWithTag("thread-schedules-retry").fetchSemanticsNodes().size == 1 }
            compose.onAllNodesWithText("Nothing posts here yet.").assertCountEquals(0)
        }
    }

    /** Row 295: the runs read before stay when Hermes refuses the next read; with none saved, one line with Retry reads them again. */
    @Test fun aFailedReadKeepsASchedulesSavedRuns() = withFixture(content = pictured) { vm, fixture ->
        val key = "cron-history:task-a"
        fun runs() = compose.onAllNodesWithTag("schedule-run-open:chat-b").fetchSemanticsNodes().size
        fun retry() = compose.onAllNodesWithTag("schedule-history-retry:task-a").fetchSemanticsNodes().size
        compose.runOnIdle { vm.tab("Tasks") }
        await { vm.data.value["crons"]?.has("jobs") == true }
        compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:task-a"))
        await { vm.data.value[key]?.has("runs") == true }
        compose.onNodeWithTag("schedule-card:task-a").performClick()
        await { runs() == 1 }
        fixture.cronRunsStatus = 503
        compose.runOnIdle { reloadScheduleRun(vm, fixture.jobs.getValue("task-a"), quiet = true) }
        await { vm.data.value[key]?.has("_error") == true }
        compose.waitForIdle()
        assertEquals("The saved run stays", 1, runs())
        assertEquals(0, retry())
        fixture.cronRunsStatus = null
        // Read before its first run, a schedule has an empty list saved; a failed read after the run doesn't say there was none.
        for (saved in listOf(json(), json("runs" to JSONArray()))) {
            compose.runOnIdle { vm.storeData(key, saved.put("_error", "Synthetic refusal")) }
            await { runs() == 0 && retry() == 1 }
            compose.onAllNodesWithText("No recorded runs yet.").assertCountEquals(0)
        }
        compose.onNodeWithTag("schedule-history-retry:task-a").performScrollTo().performClick()
        await { runs() == 1 && retry() == 0 }
    }

    /** Row 295: a task can still be given to a profile read before; with no list saved, the menu offers to read it again. */
    @Test fun aFailedReadKeepsTheProfilesATaskCanGoTo() = withFixture(content = { vm, _ -> KanbanScreen(vm) }) { vm, _ ->
        val key = "navigation-profiles"
        fun inMenu(text: String) = compose.onAllNodes(hasText(text) and hasAnyAncestor(isPopup())).fetchSemanticsNodes().size
        await { vm.data.value[key]?.has("profiles") == true && compose.onAllNodesWithTag("kanban-new-task").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { vm.storeData(key, JSONObject(vm.data.value.getValue(key).toString()).put("_error", "Synthetic refusal")) }
        compose.onNodeWithTag("kanban-new-task").performClick()
        compose.onNodeWithText("Bot profile: Unassigned").performScrollTo().performClick()
        await { inMenu("Unassigned") == 1 }
        assertEquals(0, inMenu("Retry profiles"))
        val listed = compose.onAllNodes(hasClickAction() and hasAnyAncestor(isPopup())).fetchSemanticsNodes().size
        assertTrue("The saved profiles are gone", listed > 1)
        compose.runOnIdle { vm.storeData(key, json("profiles" to JSONArray(), "_error" to "Synthetic refusal")) }
        await { inMenu("Retry profiles") == 1 }
        compose.onNode(hasText("Retry profiles") and hasAnyAncestor(isPopup())).performClick()
        await { vm.data.value[key]?.has("profiles") == true }
        await { inMenu("Retry profiles") == 0 && compose.onAllNodes(hasClickAction() and hasAnyAncestor(isPopup())).fetchSemanticsNodes().size == listed }
    }

    /** Row 116: the profiles arrive while the menu is open; the row Unassigned above them must not move. */
    @Test fun theAssigneeMenuStandsStillWhenTheProfilesArrive() = withFixture(content = { vm, _ -> KanbanScreen(vm) }) { vm, _ ->
        val key = "navigation-profiles"
        await { vm.data.value[key]?.has("profiles") == true && compose.onAllNodesWithTag("kanban-new-task").fetchSemanticsNodes().isNotEmpty() }
        val answer = vm.data.value.getValue(key)
        compose.onNodeWithTag("kanban-new-task").performClick()
        compose.runOnIdle { vm.storeData(key, json("_loading" to true)) }
        compose.onNodeWithText("Bot profile: Unassigned").performScrollTo().performClick()
        await { compose.onAllNodesWithText("Loading profiles…").fetchSemanticsNodes().isNotEmpty() }
        fun row() = with(compose.density) { compose.onNode(hasText("Unassigned") and hasClickAction() and hasAnyAncestor(isPopup())).fetchSemanticsNode().positionOnScreen.y.toDp().value }
        compose.waitForIdle(); Thread.sleep(700)
        val waiting = row()
        for (count in listOf(2, 6)) {
            compose.runOnIdle { vm.storeData(key, if (count == 2) answer else json("profiles" to JSONArray((1..count).map { json("name" to "p$it") }))) }
            await { compose.onAllNodesWithText("Loading profiles…").fetchSemanticsNodes().isEmpty() }
            compose.waitForIdle(); Thread.sleep(700)
            assertEquals("dp on the screen of the row Unassigned with $count profiles", waiting, row(), .5f)
        }
    }

    @Test fun projectTaskRestoresItsBoardAndCommentWithoutTheHubRow() {
        val restoration = StateRestorationTester(compose)
        withFixture(restoration = restoration, prepare = { vm, fixture ->
            fixture.boardTasks["t_work"] = json("id" to "t_work", "title" to "Book the hotel", "status" to "todo",
                "project_id" to "p_project_a", "_board" to "work")
            vm.storeData("projects-open", json("id" to "p_project_a", "at" to System.currentTimeMillis()))
        }, content = { vm, _ -> Box(Modifier.height(300.dp)) { NativeProjectsScreen(vm) } }) { vm, fixture ->
            await { vm.data.value["native-project:p_project_a"]?.optJSONObject("project") != null }
            val list = compose.onNodeWithTag("projects-list")
            list.performScrollToNode(hasTestTag("project-hub"))
            await { compose.onAllNodesWithTag("project-task:t_work").fetchSemanticsNodes().isNotEmpty() }
            val drawn = java.util.concurrent.CountDownLatch(1)
            fixture.beforeTaskDetail = { drawn.await(20, java.util.concurrent.TimeUnit.SECONDS) }
            compose.onNodeWithTag("project-task:t_work").performScrollTo().performClick()
            compose.onNodeWithTag("kanban-detail").assertExists()
            drawn.countDown()
            val comment = compose.onNodeWithTag("kanban-comment-input")
            await { compose.onAllNodesWithTag("kanban-comment-input").fetchSemanticsNodes().isNotEmpty() }
            comment.performScrollTo().performTextInput("Keep my words")
            list.performScrollToIndex(0)
            compose.onNodeWithTag("project-hub").assertDoesNotExist()
            fun reads() = fixture.requests.count { it.string("path") == "/api/plugins/kanban/tasks/t_work" && it.string("query").contains("board=work") }
            val before = reads()
            restoration.emulateSavedInstanceStateRestore()
            await { reads() > before && compose.onAllNodesWithTag("kanban-comment-input").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("project-hub").assertDoesNotExist()
            comment.assertTextContains("Keep my words")
            fixture.boardTasks.remove("t_work")
            compose.onNodeWithTag("kanban-detail-refresh").performClick()
            await { compose.onAllNodesWithText("That task is gone.").fetchSemanticsNodes().size == 1 }
            comment.performScrollTo().assertTextContains("Keep my words")
            compose.onNodeWithTag("kanban-comment-send").assertIsNotEnabled()
            compose.onNodeWithTag("kanban-detail-refresh").assertIsNotEnabled()
        }
    }

    @Test fun aVanishedSpaceKeepsReadableCopyableWordsAfterTurningUntilDiscarded() {
        org.junit.Assume.assumeTrue(compose.activity.resources.configuration.smallestScreenWidthDp < 480)
        lateinit var rebind: () -> Unit
        withFixture(rebindContent = { rebind = it }) { vm, fixture ->
        val words = "My own draft, not a room message"
        val oldRoomLine = "Old room conversation"
        fixture.roomEvents += json("event_id" to "old-room-line", "kind" to "message.user", "payload" to json("text" to oldRoomLine))
        compose.runOnIdle { vm.navigate("Bots") }
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && vm.botMode.state.value.spaces.isNotEmpty() }
        compose.runOnIdle { vm.openBotSpace("fixture-room") }
        await { vm.botMode.state.value.selectedSpace == "fixture-room" && !vm.botMode.state.value.loading }
        compose.onNodeWithTag("bot-shared-composer").performTextInput(words)
        fixture.roomDeleted = true
        compose.runOnIdle { vm.botMode.refresh() }
        await { vm.botMode.state.value.spaces.isEmpty() && !vm.botMode.state.value.loading }
        compose.onNodeWithText("This shared space isn't available any more. Your draft is kept.").assertIsDisplayed()
        compose.onNodeWithText(words).assertIsDisplayed()
        compose.onNodeWithTag("bot-shared-composer").assertDoesNotExist()
        compose.onNodeWithText(oldRoomLine).assertDoesNotExist()
        compose.runOnIdle { vm.showBotMode() }
        compose.onNodeWithTag("space-draft:fixture-room").performClick()
        val activity = compose.activity
        val original = activity.requestedOrientation
        val before = activity.resources.configuration.orientation
        val landscape = before != android.content.res.Configuration.ORIENTATION_LANDSCAPE
        try {
            compose.runOnUiThread { compose.activity.requestedOrientation = if (landscape)
                android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
            await { compose.activity.resources.configuration.orientation != before }
            if (compose.activity !== activity) rebind()
            compose.onNodeWithText(words).assertIsDisplayed()
            compose.onNodeWithText("Copy").performClick()
            compose.runOnIdle {
                val clipboard = compose.activity.getSystemService(android.content.ClipboardManager::class.java)
                assertEquals(words, clipboard.primaryClip?.getItemAt(0)?.text?.toString())
                clipboard.clearPrimaryClip()
            }
            compose.onNodeWithText("Discard").performClick()
            compose.onNodeWithTag("space-draft:fixture-room").assertDoesNotExist()
        } finally { compose.runOnUiThread { compose.activity.requestedOrientation = original } }
        }
    }

    @Test fun deletingTheOpenSharedSpaceLeavesTheCopyAndDiscardPage() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.navigate("Bots") }
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && vm.botMode.state.value.spaces.isNotEmpty() }
        compose.runOnIdle { vm.openBotSpace("fixture-room") }
        await { vm.botMode.state.value.canDelete && !vm.botMode.state.value.loading }
        compose.onNodeWithTag("bot-shared-composer").performTextInput("Unsent words from this space")
        compose.onNodeWithContentDescription("Shared-space actions").performClick()
        compose.onNodeWithText("Delete shared space").performClick()
        compose.onNodeWithText("Delete space").performClick()
        await { fixture.roomDeleted && !vm.botMode.state.value.loading }
        compose.runOnIdle { vm.showBotMode() }
        compose.onNodeWithTag("space-draft:fixture-room").performClick()
        compose.onNodeWithText("Unsent words from this space").assertIsDisplayed()
        compose.onNodeWithText("Copy").assertIsDisplayed()
        compose.onNodeWithText("Discard").performClick()
        compose.onNodeWithTag("space-draft:fixture-room").assertDoesNotExist()
    }

    @Test fun aProjectComposesOnlyNearbyChatsAndCanOpenTheSixtieth() = withFixture(
        prepare = { vm, fixture ->
            val rows = (1..60).map { number ->
                val id = "project-$number"
                fixture.addListedChat(id, "Project chat $number", 1_800_000_100.0 - number)
                json("id" to id, "title" to "Project chat $number", "profile" to "default", "last_active" to 1_800_000_100 - number)
            }
            fixture.projectSessionTrees["p_project_a"] = json("id" to "p_project_a",
                "sessionIds" to JSONArray(rows.map { it.getString("id") }), "previewSessions" to JSONArray(rows))
            vm.storeData("projects-open", json("id" to "p_project_a", "at" to System.currentTimeMillis()))
        },
        content = { vm, _ -> NativeProjectsScreen(vm) },
    ) { vm, fixture ->
        fun looks() = fixture.requests.count { it.string("path") == "/api/plugins/beacon/mobile/lost-turns" && it.string("query").contains("project-1") }
        await { vm.data.value["native-project:p_project_a"]?.optJSONObject("tree")?.optJSONArray("sessionIds")?.length() == 60 }
        val list = compose.onNodeWithTag("projects-list")
        list.performScrollToNode(hasTestTag("project-conversations"))
        list.performScrollToNode(hasText("Project chat 1"))
        compose.onNodeWithText("Project chat 1").assertIsDisplayed()
        // An eagerly rendered Column has semantics for the offscreen rows, even if their bounds are clipped.
        compose.onNodeWithText("Project chat 60", useUnmergedTree = true).assertDoesNotExist()
        await { looks() > 0 }
        val before = looks()
        list.performScrollToNode(hasText("Project chat 60"))
        compose.onNodeWithTag("project-conversations").assertDoesNotExist()
        val id = "project-fresh"
        val tree = fixture.projectSessionTrees.getValue("p_project_a")
        fixture.addListedChat(id, "Project fresh", 1_800_000_101.0)
        fixture.projectSessionTrees["p_project_a"] = JSONObject(tree.toString()).apply {
            getJSONArray("sessionIds").put(id)
            getJSONArray("previewSessions").put(json("id" to id, "title" to "Project fresh", "profile" to "default", "last_active" to 1_800_000_101))
        }
        compose.runOnIdle { vm.loadNativeProjects("p_project_a", force = true) }
        await { looks() == before + 1 }
        assertEquals(before + 1, looks())
        compose.onNodeWithText("Project chat 60").assertIsDisplayed()
        list.performScrollToNode(hasTestTag("project-conversations"))
        compose.waitForIdle()
        assertEquals(before + 1, looks())
        list.performScrollToNode(hasText("Project chat 60"))
        compose.onNodeWithText("Project chat 60").performClick()
        await { vm.chat.value.sessionId == "project-60" }
    }

    @Test fun projectHubJoinsTasksAndSchedulesAndOpensExistingScreens() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_project"] = json("id" to "t_project", "title" to "Pack travel documents", "body" to "", "status" to "todo",
                "assignee" to "default", "priority" to 0, "project_id" to "p_project_a")
            fixture.boardTasks["t_other_board"] = json("id" to "t_other_board", "title" to "Book the hotel", "body" to "", "status" to "todo",
                "assignee" to "default", "priority" to 0, "project_id" to "p_project_a", "_board" to "work")
            fixture.boardTasks["t_other"] = json("id" to "t_other", "title" to "Unfiled task", "body" to "", "status" to "todo", "assignee" to "default", "priority" to 0)
            fixture.jobs["task-outside"] = json("id" to "task-outside", "name" to "Outside schedule", "workdir" to "D:/elsewhere",
                "schedule_display" to "0 9 * * *", "paused" to false, "enabled" to true)
            vm.storeData("projects-open", json("id" to "p_project_a", "at" to System.currentTimeMillis()))
        },
        content = { vm, _ -> NativeProjectsScreen(vm) },
    ) { vm, fixture ->
        await { vm.data.value["native-project:p_project_a"]?.optJSONObject("project") != null }
        compose.onNodeWithTag("projects-list").performScrollToNode(hasTestTag("project-hub"))
        await { compose.onAllNodesWithTag("project-task:t_project").fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodesWithTag("project-task:t_other_board").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("project-task:t_other").assertDoesNotExist()
        await { vm.data.value[KANBAN_BOARDS_KEY] != null && vm.data.value[kanbanBoardKey("work")] != null }
        compose.onNodeWithTag("project-task:t_other_board").performScrollTo().performClick()
        await { compose.onAllNodesWithTag("kanban-detail").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("Chat", vm.ui.value.tab)
        assertTrue(fixture.requests.any { it.string("path") == "/api/plugins/kanban/tasks/t_other_board" && it.getString("query").contains("board=work") })
        compose.onNodeWithTag("kanban-detail-close").performClick()
        await { compose.onAllNodesWithTag("kanban-detail").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("projects-list").performScrollToNode(hasTestTag("project-hub"))
        await { compose.onAllNodesWithTag("project-schedule:task-a").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("project-schedule:task-outside").assertDoesNotExist()
        // Row 295: after a failed read a saved list without a schedule of this project says the failure, not that there is none.
        val crons = vm.data.value.getValue("crons")
        compose.runOnIdle { vm.storeData("crons", json("jobs" to JSONArray(), "_error" to "Synthetic refusal")) }
        await { compose.onAllNodesWithTag("project-schedules-retry").fetchSemanticsNodes().size == 1 }
        compose.onAllNodesWithText("No schedules in this project").assertCountEquals(0)
        compose.runOnIdle { vm.storeData("crons", crons) }
        await { compose.onAllNodesWithTag("project-schedule:task-a").fetchSemanticsNodes().isNotEmpty() }
        val project = vm.data.value.getValue("native-project:p_project_a")
        compose.runOnIdle { vm.storeData("native-project:p_project_a", JSONObject(project.toString()).put("_error", "Synthetic refusal").also { it.remove("tree") }) }
        compose.onNodeWithTag("projects-list").performScrollToNode(hasTestTag("project-conversations"))
        await { compose.onAllNodesWithTag("project-chats-retry").fetchSemanticsNodes().size == 1 }
        compose.onAllNodesWithText("No chats yet").assertCountEquals(0)
        compose.runOnIdle { vm.storeData("native-project:p_project_a", project) }
        compose.onNodeWithTag("projects-list").performScrollToNode(hasTestTag("project-hub"))
        compose.onNodeWithTag("project-schedule:task-a").performScrollTo().performClick()
        await { vm.ui.value.tab == "Tasks" }
    }

    @Test fun kanbanSwipesBetweenColumnsAndLongPressDrags() = withFixture(
        prepare = { _, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_todo"] = json("id" to "t_todo", "title" to "Plan the route", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0)
            fixture.boardTasks["t_ready"] = json("id" to "t_ready", "title" to "Book tickets", "body" to "", "status" to "ready", "assignee" to "", "priority" to 0)
            fixture.boardTasks["t_running"] = json("id" to "t_running", "title" to "Check the passport", "body" to "", "status" to "running", "assignee" to "default", "priority" to 0)
        },
        content = { vm, _ -> FoldedBoard { KanbanScreen(vm) } },
    ) { vm, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_todo").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-tab:todo").assertIsSelected()

        // Swipe moves between columns on the phone and the tab follows.
        compose.onNodeWithTag("kanban-pager").performTouchInput { swipeLeft() }
        await { compose.onAllNodes(hasTestTag("kanban-tab:ready") and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodesWithTag("kanban-edit:t_ready").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-pager").performTouchInput { swipeRight() }
        await { compose.onAllNodes(hasTestTag("kanban-tab:todo") and isSelected()).fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodesWithTag("kanban-edit:t_todo").fetchSemanticsNodes().isNotEmpty() }

        // A drop on Running is refused on the card: no request, no confirm and no toast.
        dragCardTo("kanban-edit:t_todo", "kanban-tab:running")
        await { compose.onAllNodesWithTag("kanban-move-error:t_todo", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-move-error:t_todo", useUnmergedTree = true).assertTextContains("Hermes starts a task when its worker claims it.")
        assertFalse(vm.ui.value.notice.contains("Hermes starts a task when its worker claims it."))
        compose.waitForIdle()
        assertEquals("todo", fixture.boardTasks.getValue("t_todo").string("status"))
        assertTrue("No PATCH reaches Hermes for a refused drop", fixture.requests.none { it.string("method") == "PATCH" && it.string("path").endsWith("/tasks/t_todo") })

        // Dropping on Ready applies at the drop, with no confirmation dialog.
        dragCardTo("kanban-edit:t_todo", "kanban-tab:ready")
        await { fixture.boardTasks.getValue("t_todo").string("status") == "ready" }
        compose.onNodeWithText("Move to Ready?").assertDoesNotExist()
        val readyPatch = fixture.requests.last { it.string("method") == "PATCH" && it.string("path").endsWith("/tasks/t_todo") }
        assertEquals("ready", readyPatch.getJSONObject("body").string("status"))

        // Moving a Ready card to To do is a plain move made at the drop.
        compose.onNodeWithTag("kanban-tab:ready").performClick()
        await { compose.onAllNodesWithTag("kanban-edit:t_ready").fetchSemanticsNodes().isNotEmpty() }
        dragCardTo("kanban-edit:t_ready", "kanban-tab:todo")
        await { fixture.boardTasks.getValue("t_ready").string("status") == "todo" }
        val patch = fixture.requests.last { it.string("method") == "PATCH" && it.string("path").endsWith("/tasks/t_ready") }
        assertEquals("todo", patch.getJSONObject("body").string("status"))
        assertTrue(patch.getString("query").contains("board=default"))
        await { compose.onAllNodes(hasTestTag("kanban-tab:todo") and isSelected()).fetchSemanticsNodes().isNotEmpty() }

        // Moving off Running is refused on the card; it asks nothing and sends nothing.
        compose.onNodeWithTag("kanban-tab:running").performClick()
        await { compose.onAllNodesWithTag("kanban-edit:t_running").fetchSemanticsNodes().isNotEmpty() }
        openTaskMenu("t_running")
        compose.onNode(hasText("Move to To do") and hasAnyAncestor(isPopup())).performClick()
        await { compose.onAllNodesWithTag("kanban-move-error:t_running", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-move-error:t_running", useUnmergedTree = true).assertTextContains("Stop its run before moving it.")
        compose.onNodeWithText("Move to To do?").assertDoesNotExist()
        assertEquals("running", fixture.boardTasks.getValue("t_running").string("status"))
        assertTrue("No PATCH reaches Hermes for a running card", fixture.requests.none { it.string("method") == "PATCH" && it.string("path").endsWith("/tasks/t_running") })
    }

    @Test fun kanbanDropIgnoresAHiddenColumnsOldBounds() = withFixture(
        prepare = { _, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_blocked"] = json("id" to "t_blocked", "title" to "Blocked card", "body" to "", "status" to "blocked", "assignee" to "", "priority" to 0)
            fixture.boardTasks["t_move"] = json("id" to "t_move", "title" to "Room to move", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0)
        },
        content = { vm, _ -> FoldedBoard { KanbanScreen(vm) } },
    ) { _, fixture ->
        await { compose.onAllNodesWithTag("kanban-tab:blocked").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-tab:blocked").performClick()
        await { compose.onAllNodesWithTag("kanban-edit:t_blocked").fetchSemanticsNodes().isNotEmpty() }
        openTaskMenu("t_blocked")
        compose.onNodeWithText("Move to To do").performClick()
        await { fixture.boardTasks.getValue("t_blocked").string("status") == "todo" }
        await { compose.onAllNodesWithTag("kanban-tab:blocked").fetchSemanticsNodes().isEmpty() }

        // The Done tab now sits where the removed Blocked tab was; only the shown columns may take a drop.
        await { compose.onAllNodesWithTag("kanban-edit:t_move").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        dragCardTo("kanban-edit:t_move", "kanban-tab:done")
        await { compose.onAllNodesWithText("Move to Done?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-completion-result").performTextInput("Reviewed the moved card.")
        compose.onNode(hasText("Move") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        await { fixture.boardTasks.getValue("t_move").string("status") == "done" }
    }

    @Test fun kanbanRefreshHidingAColumnKeepsTheDropTargetCurrent() = withFixture(
        prepare = { _, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_blocked"] = json("id" to "t_blocked", "title" to "Blocked card", "body" to "", "status" to "blocked", "assignee" to "", "priority" to 0)
            fixture.boardTasks["t_move"] = json("id" to "t_move", "title" to "Room to move", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0)
        },
        content = { vm, _ -> KanbanScreen(vm) },
        widthDp = 1500,
    ) { _, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_move").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("kanban-tab:todo").assertCountEquals(0)
        compose.onNodeWithTag("kanban-list:blocked").assertExists()

        // The card's status and drag keys stay unchanged while a tablet-width refresh removes Blocked.
        compose.runOnIdle { fixture.boardTasks.getValue("t_blocked").put("status", "todo") }
        compose.onNodeWithContentDescription("Refresh board").performClick()
        await { compose.onAllNodesWithTag("kanban-list:blocked").fetchSemanticsNodes().isEmpty() }
        compose.waitForIdle()

        // Done now occupies the area Blocked had; the handler must resolve that target at drop time.
        dragCardTo("kanban-edit:t_move", "kanban-list:done")
        await { compose.onAllNodesWithText("Move to Done?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-completion-result").performTextInput("Moved after the column refresh.")
        compose.onNode(hasText("Move") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        await { fixture.boardTasks.getValue("t_move").string("status") == "done" }
    }

    @Test fun kanbanPartlyScrolledCardDropsOnTheVisibleTab() = withFixture(
        prepare = { _, fixture ->
            fixture.boardTasks.clear()
            repeat(18) { index ->
                fixture.boardTasks["t_$index"] = json("id" to "t_$index", "title" to "Plan step $index", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0)
            }
        },
        content = { vm, _ -> FoldedBoard { KanbanScreen(vm) } },
    ) { _, fixture ->
        await { visibleKanbanCardTags().isNotEmpty() }
        val list = compose.onNodeWithTag("kanban-list:todo")
        val initial = visibleKanbanCardTags()
            .map { tag -> tag to compose.onNodeWithTag("kanban-edit:$tag").fetchSemanticsNode() }
            .sortedBy { it.second.positionInRoot.y }
            .first { (_, node) -> node.boundsInRoot.height >= node.size.height - 1f }
        val targetTag = initial.first
        val fullHeight = initial.second.size.height.toFloat()
        val scrollBy = (fullHeight * 0.5f).coerceAtLeast(24f)
        list.performTouchInput {
            down(Offset(width - 2f, center.y + scrollBy / 2f))
            advanceEventTime(50L)
            moveTo(Offset(width - 2f, center.y - scrollBy / 2f))
            advanceEventTime(300L)
            up()
        }
        compose.waitForIdle()

        val card = compose.onNodeWithTag("kanban-edit:$targetTag").fetchSemanticsNode()
        val listBounds = list.fetchSemanticsNode().boundsInRoot
        val visible = card.boundsInRoot
        assertTrue("target card must be partly scrolled out of view: visible=$visible fullHeight=$fullHeight list=$listBounds",
            visible.top >= listBounds.top - 1f && visible.bottom <= listBounds.bottom + 1f && visible.height < fullHeight - 4f && visible.height > 20f)

        val root = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val from = visible.center - root.topLeft
        val to = compose.onNodeWithTag("kanban-tab:done").fetchSemanticsNode().boundsInRoot.center - root.topLeft
        compose.onRoot().performTouchInput {
            down(from)
            advanceEventTime(viewConfiguration.longPressTimeoutMillis + 150L)
            moveTo(to)
            advanceEventTime(120L)
            up()
        }
        await { compose.onAllNodesWithText("Move to Done?").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-completion-result").performTextInput("Moved from a partly visible card.")
        compose.onNode(hasText("Move") and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
        await { fixture.boardTasks.getValue(targetTag).string("status") == "done" }
    }

    @Test fun kanbanFromChatOpensTheOriginatingConversation() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_from"] = json("id" to "t_from", "title" to "Reply to reading list", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-b")
            fixture.boardTasks["t_no_origin"] = json("id" to "t_no_origin", "title" to "No matching chat", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-missing")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = listOf(json("id" to "chat-b", "title" to "Reading list", "profile" to "default")))
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { vm, _ ->
        await { compose.onAllNodesWithTag("kanban-from:t_from").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_from").assertTextContains("From: Reading list")
        compose.onNodeWithTag("kanban-from:t_no_origin").assertDoesNotExist()
        compose.onNodeWithTag("kanban-from:t_from").performClick()
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-b" }
    }

    /** Row 485: sixteen Ready cards, the twelfth made in [chat]. */
    private fun longBoard(fixture: NativeExperienceFixture, chat: String) {
        fixture.boardTasks.clear()
        fixture.boardTasks["t_first"] = json("id" to "t_first", "title" to "First to do", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0)
        for (at in 1..16) fixture.boardTasks["t_$at"] = json("id" to "t_$at", "title" to "Ready task $at", "body" to "", "status" to "ready", "assignee" to "", "priority" to 0)
            .apply { if (at == 12) put("session_id", chat) }
    }
    private fun top(tag: String) = compose.onAllNodesWithTag(tag, useUnmergedTree = true).fetchSemanticsNodes().singleOrNull()?.positionInRoot
    private fun back() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
    /** What stands on the screen when the board did not come back as it was: whose it is, its column and cards, and any line above the page. */
    private fun boardNow(vm: BeaconViewModel): String {
        fun tag(node: androidx.compose.ui.semantics.SemanticsNode) = node.config.getOrNull(SemanticsProperties.TestTag).orEmpty()
        val shown = compose.onAllNodes(SemanticsMatcher("the board and the lines above the page") { node ->
            tag(node).let { it.startsWith("kanban-") || it.startsWith("tasks-tab-") || it.endsWith("-banner") || it == "signin-lapsed-bar" }
        }, useUnmergedTree = true).fetchSemanticsNodes()
        return "profile ${vm.ui.value.profile}, client ${vm.client?.scope?.profile}, page ${vm.ui.value.tab}/${vm.ui.value.tasksTab}, connected ${vm.ui.value.connected}; " + shown.joinToString { node ->
            val selected = node.config.getOrNull(SemanticsProperties.Selected) == true
            "${tag(node)}${if (selected) " SELECTED" else ""} at ${node.positionInRoot.x.toInt()},${node.positionInRoot.y.toInt()}"
        }
    }
    /** Scrolls the open board to the card made in a chat, opens that chat from its From line, goes Back and expects the card in the same place. */
    private fun fromAndBack(vm: BeaconViewModel, chat: String, goBack: () -> Unit = { back() }) {
        await { compose.onAllNodesWithTag("kanban-list:ready").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-list:ready").performScrollToNode(hasTestTag("kanban-edit:t_12"))
        await { compose.onAllNodesWithTag("kanban-from:t_12").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        val before = checkNotNull(top("kanban-from:t_12"))
        compose.onNodeWithTag("kanban-from:t_12").performClick()
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == chat && vm.chat.value.projectionReady }
        compose.waitForIdle()
        goBack()
        compose.waitForIdle()
        assertEquals("Back returns to the board, not to History", "Tasks" to false, vm.ui.value.tab to vm.ui.value.showSessions)
        assertEquals("Board", vm.ui.value.tasksTab)
        // The refresh line may stand above the cards for a moment.
        try { await { top("kanban-from:t_12")?.let { kotlin.math.abs(it.y - before.y) < 2f && kotlin.math.abs(it.x - before.x) < 2f } == true } }
        catch (e: androidx.compose.ui.test.ComposeTimeoutException) { throw AssertionError("The From line was at ${before.x.toInt()},${before.y.toInt()} and did not come back there: ${boardNow(vm)}", e) }
    }

    /** Row 485: Back from a card's chat shows the same column at the same height; Back in any other chat still opens History. */
    @Test fun backFromACardsChatReturnsToTheSamePlaceOnTheBoard() = withFixture(prepare = { _, fixture -> longBoard(fixture, "chat-b") }, content = { vm, _ -> FoldedBoard { BeaconRoot(vm) } }) { vm, _ ->
        compose.runOnIdle { vm.tab("Kanban") }
        await { compose.onAllNodesWithTag("kanban-tab:ready").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-tab:ready").performClick()
        fromAndBack(vm, "chat-b")
        compose.onNodeWithTag("kanban-tab:ready").assertIsSelected()
        // The same chat opened any other way is an ordinary chat again, and the board then opens afresh.
        compose.runOnIdle { vm.tab("Chat"); vm.selectSession("chat-b") }
        await { vm.ui.value.tab == "Chat" && vm.chat.value.projectionReady }
        compose.waitForIdle()
        back()
        await { vm.ui.value.showSessions }
        assertEquals("Chat", vm.ui.value.tab)
        compose.runOnIdle { vm.tab("Kanban") }
        await { compose.onAllNodesWithTag("kanban-tab:todo").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-tab:todo").assertIsSelected()
    }

    /** Row 485: a chat of another profile goes back to the board of the profile it was opened from. */
    @Test fun backFromAnotherProfilesChatReturnsToTheSamePlaceOnTheBoard() = fromAnotherProfilesChatAndBack { back() }

    /** The same when the switch back is slow: the other profile's board already stands when his own takes its place. */
    @Test fun aSlowWayBackFromAnotherProfilesChatReturnsToTheSamePlaceOnTheBoard() = fromAnotherProfilesChatAndBack { vm ->
        compose.runOnIdle { vm.tab("Kanban") }
        await { compose.onAllNodesWithTag("kanban-list:todo").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("the other profile's board", "coder", vm.ui.value.profile)
        compose.runOnIdle { vm.returnToBoard("default") }
        await { vm.ui.value.profile == "default" }
    }

    private fun fromAnotherProfilesChatAndBack(widthDp: Int = 0, goBack: (BeaconViewModel) -> Unit) = withFixture(
        prepare = { vm, fixture ->
            fixture.addProfileConversation("coder", "chat-coder", "Coder notes")
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b"), "coder" to setOf("chat-coder"))
            longBoard(fixture, "chat-coder")
            vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
        },
        content = { vm, _ -> if (widthDp == 0) FoldedBoard { BeaconRoot(vm) } else BeaconRoot(vm) },
        widthDp = widthDp,
    ) { vm, _ ->
        compose.runOnIdle { vm.tab("Kanban") }
        if (widthDp == 0) {
            await { compose.onAllNodesWithTag("kanban-tab:ready").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("kanban-tab:ready").performClick()
        }
        fromAndBack(vm, "chat-coder") { goBack(vm) }
        assertEquals("default", vm.ui.value.profile)
        if (widthDp == 0) compose.onNodeWithTag("kanban-tab:ready").assertIsSelected()
    }

    /** Row 485: on a wide window, where Back in a chat otherwise leaves Beacon, it returns to the same columns too. */
    @Test fun backFromACardsChatReturnsToTheWideBoard() = withFixture(prepare = { _, fixture -> longBoard(fixture, "chat-b") }, widthDp = 1500) { vm, _ ->
        compose.runOnIdle { vm.tab("Kanban") }
        fromAndBack(vm, "chat-b")
    }

    /** The same from another profile's chat: the wide board of the profile it was opened from comes back. */
    @Test fun backFromAnotherProfilesChatReturnsToTheWideBoard() = fromAnotherProfilesChatAndBack(widthDp = 1500) { back() }

    /** Row 113: a card names its chat from Hermes by id when the loaded list does not hold it. */
    @Test fun kanbanFromChatFindsAnArchivedAndAnOtherProfileChat() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.addProfileConversation("default", "chat-arch", "Old planning")
            fixture.sessions.getValue("chat-arch").getJSONObject("info").put("hidden", true)
            fixture.addProfileConversation("coder", "chat-coder", "Coder notes")
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-arch"), "coder" to setOf("chat-coder"))
            fixture.boardTasks["t_arch"] = json("id" to "t_arch", "title" to "Plan the archive", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-arch")
            fixture.boardTasks["t_coder"] = json("id" to "t_coder", "title" to "Coder follow-up", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-coder", "created_by" to "coder")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = listOf(fixture.snapshot("chat-a").put("profile", "default")))
            vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { vm, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_arch").fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodesWithTag("kanban-edit:t_coder").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_arch").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_coder").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_arch").assertTextContains("From: Old planning")
        compose.onNodeWithTag("kanban-from:t_coder").assertTextContains("From: Coder notes")
        assertTrue("the list holds neither chat", vm.ui.value.sessions.none { sessionRowId(it) == "chat-arch" || sessionRowId(it) == "chat-coder" })
        compose.onNodeWithTag("kanban-from:t_arch").performClick()
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-arch" }
        compose.onNodeWithTag("kanban-from:t_coder").performClick()
        await { vm.ui.value.profile == "coder" && vm.chat.value.sessionId == "chat-coder" }
    }

    /** Row 113: the card's created_by profile is asked first, and another profile's chat is marked. */
    @Test fun kanbanFromCardUsesCreatedByProfileAndMarksAnotherProfile() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.addProfileConversation("default", "chat-own", "Own notes")
            fixture.addProfileConversation("coder", "chat-coder", "Coder notes")
            fixture.sessions.getValue("chat-own").getJSONObject("info").put("hidden", true)
            fixture.sessions.getValue("chat-coder").getJSONObject("info").put("hidden", true)
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-own"), "coder" to setOf("chat-coder"))
            fixture.boardTasks["t_own"] = json("id" to "t_own", "title" to "Own card", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-own", "created_by" to "default")
            fixture.boardTasks["t_coder"] = json("id" to "t_coder", "title" to "Coder card", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-coder", "created_by" to "coder")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList())
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { _, fixture ->
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_own").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_coder").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("created_by is asked first and alone when it has the chat", listOf("coder"),
            fixture.requests.filter { it.string("path") == "/api/sessions/chat-coder" }.map { it.string("profile") })
        assertEquals(listOf("default"), fixture.requests.filter { it.string("path") == "/api/sessions/chat-own" }.map { it.string("profile") })
        assertTrue("another profile's chat carries the profile mark",
            compose.onAllNodesWithTag("kanban-from-profile:t_coder", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue("the current profile's chat has no profile mark",
            compose.onAllNodesWithTag("kanban-from-profile:t_own", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    /** Row 113: changing the loaded History list while the board is open keeps the chat's From line. */
    @Test fun kanbanFromLineFollowsHistoryListChanges() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_follow"] = json("id" to "t_follow", "title" to "Follow the chat", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-b")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = listOf(fixture.snapshot("chat-b").put("profile", "default")))
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { vm, fixture ->
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_follow").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_follow").assertTextContains("From: Reading list")
        // An Archived/Threads filter or a hidden source drops the chat from the loaded list.
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList()) }
        await { fixture.requests.any { it.string("path") == "/api/sessions/chat-b" && it.string("profile") == "default" } }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_follow").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_follow").assertTextContains("From: Reading list")
    }

    /** Row 113: a lookup that fails while Hermes is unreachable is asked again when reachability returns. */
    @Test fun kanbanFromLineAppearsWhenHermesComesBack() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.addProfileConversation("default", "chat-away", "Away chat")
            fixture.sessions.getValue("chat-away").getJSONObject("info").put("hidden", true)
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-away"))
            fixture.boardTasks["t_away"] = json("id" to "t_away", "title" to "Wait for Hermes", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-away")
            fixture.failSessionDetailWith = "chat-away" to java.net.ConnectException("Synthetic connection refused")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = true, sessions = emptyList())
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { vm, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_away").fetchSemanticsNodes().isNotEmpty() }
        await { fixture.requests.any { it.string("path") == "/api/sessions/chat-away" } }
        // Hermes is away: nothing answers, so the unreachable mark holds until it is back.
        fixture.refuseConnection = true
        compose.runOnIdle { HermesReach.failed(fixture.scope.origin, java.net.ConnectException("Synthetic connection refused")) }
        await { fixture.scope.origin in HermesReach.origins.value }
        compose.waitForIdle()
        assertTrue("the failed lookup leaves no From line", compose.onAllNodesWithTag("kanban-from:t_away").fetchSemanticsNodes().isEmpty())
        fixture.failSessionDetailWith = null
        fixture.refuseConnection = false
        compose.runOnIdle { HermesReach.answered(fixture.scope.origin) }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_away").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_away").assertTextContains("From: Away chat")
        assertTrue("reachability return asks again", fixture.requests.count { it.string("path") == "/api/sessions/chat-away" } >= 2)
    }

    /** Row 113 with row 484: a Telegram chat opened from a card shows its messages. */
    @Test fun kanbanFromTelegramChatOpensTheChat() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.addProfileConversation("default", "chat-tg", "Telegram notes")
            fixture.sessions.getValue("chat-tg").getJSONObject("info").put("source", "telegram")
            fixture.sessions.getValue("chat-tg").getJSONObject("info").put("hidden", true)
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-tg"))
            fixture.boardTasks["t_tg"] = json("id" to "t_tg", "title" to "Reply on Telegram", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-tg")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList())
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { vm, fixture ->
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_tg").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_tg").performClick()
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-tg" && vm.chat.value.projectionReady &&
            vm.chat.value.messages.any { it.text.contains("Synthetic conversation for default.") } }
        assertTrue("the Telegram chat's saved message opens", vm.chat.value.messages.any { it.text.contains("Synthetic conversation for default.") })
        assertTrue("the removed import route is never called", fixture.requests.none { it.string("path") == "/api/session/import_cli" })
        assertTrue(compose.onAllNodesWithTag("kanban-from-profile:t_tg", useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    /** Row 113: a bot's work run, a scheduled run and a private chat show no From line; a normal chat still does. */
    @Test fun kanbanWorkRunScheduleAndPrivateChatShowNoFromLine() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.addProfileConversation("default", "chat-bot", "Work run")
            fixture.sessions.getValue("chat-bot").getJSONObject("info").put("source", "kanban")
            fixture.sessions.getValue("chat-bot").getJSONObject("info").put("hidden", true)
            fixture.addProfileConversation("default", "chat-cron", "Scheduled run")
            fixture.sessions.getValue("chat-cron").getJSONObject("info").put("source", "cron")
            fixture.sessions.getValue("chat-cron").getJSONObject("info").put("hidden", true)
            fixture.addProfileConversation("default", "chat-secret", "Private notes")
            fixture.sessions.getValue("chat-secret").getJSONObject("info").put("hidden", true)
            runBlocking { app.privateChats.mark(fixture.scope.session("chat-secret")) }
            fixture.addProfileConversation("default", "chat-control", "Control notes")
            fixture.sessions.getValue("chat-control").getJSONObject("info").put("hidden", true)
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-bot", "chat-cron", "chat-secret", "chat-control"))
            fixture.boardTasks["t_bot"] = json("id" to "t_bot", "title" to "Bot run", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-bot")
            fixture.boardTasks["t_cron"] = json("id" to "t_cron", "title" to "Schedule run", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-cron")
            fixture.boardTasks["t_secret"] = json("id" to "t_secret", "title" to "Private card", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-secret")
            fixture.boardTasks["t_control"] = json("id" to "t_control", "title" to "Control card", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-control")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList())
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { _, fixture ->
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_control").fetchSemanticsNodes().isNotEmpty() }
        await { listOf("chat-bot", "chat-cron", "chat-secret").all { id -> fixture.requests.any { it.string("path") == "/api/sessions/$id" } } }
        Thread.sleep(300)
        compose.waitForIdle()
        assertTrue("the bot's work run has no From line", compose.onAllNodesWithTag("kanban-from:t_bot").fetchSemanticsNodes().isEmpty())
        assertTrue("the scheduled run has no From line", compose.onAllNodesWithTag("kanban-from:t_cron").fetchSemanticsNodes().isEmpty())
        assertTrue("the private chat is not named", compose.onAllNodesWithTag("kanban-from:t_secret").fetchSemanticsNodes().isEmpty())
    }

    /** Row 113: a compressed chat keeps its name, from the listed lineage and from Hermes' newest descendant. */
    @Test fun kanbanCompressedChatKeepsItsName() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.addProfileConversation("default", "chat-comp-tip", "Compressed notes")
            fixture.addProfileConversation("default", "chat-comp-old", "")
            fixture.sessions.getValue("chat-comp-old").getJSONObject("info").put("end_reason", "compression")
            fixture.latestDescendantPaths["chat-comp-old"] = listOf("chat-comp-old", "chat-comp-tip")
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-comp-old", "chat-comp-tip"))
            fixture.boardTasks["t_comp"] = json("id" to "t_comp", "title" to "Compressed chat", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-comp-old")
            val lineage = json("id" to "chat-comp-tip", "title" to "Compressed notes", "profile" to "default",
                "_lineage_root_id" to "chat-comp-old", "_lineage_ids" to JSONArray(listOf("chat-comp-old", "chat-comp-tip")))
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = listOf(lineage))
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { vm, fixture ->
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_comp").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_comp").assertTextContains("From: Compressed notes")
        // Hiding the lineage row makes the card read the old part and follow its verified descendant.
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList()) }
        await { fixture.requests.any { it.string("path") == "/api/sessions/chat-comp-old/latest-descendant" } }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_comp").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_comp").assertTextContains("From: Compressed notes")
        compose.onNodeWithTag("kanban-from:t_comp").performClick()
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-comp-old" && vm.chat.value.projectionReady }
        // This content draws the board only, so the follow-up goes through what the composer's button calls.
        compose.runOnIdle { vm.composer(TextFieldValue("Compressed follow-up")); vm.send() }
        await { fixture.requests.any { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("text") == "Compressed follow-up" } }
    }

    /** Row 113: Refresh re-reads a kept name and removes a deleted chat's line. */
    @Test fun kanbanRefreshUpdatesAndRemovesTheFromLine() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.addProfileConversation("default", "chat-ren", "First name")
            fixture.sessions.getValue("chat-ren").getJSONObject("info").put("hidden", true)
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-ren"))
            fixture.boardTasks["t_ren"] = json("id" to "t_ren", "title" to "Rename me", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-ren")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList())
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { _, fixture ->
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_ren").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_ren").assertTextContains("From: First name")
        compose.runOnIdle { fixture.sessions.getValue("chat-ren").getJSONObject("info").put("title", "Second name") }
        compose.onNodeWithContentDescription("Refresh board").performClick()
        compose.waitUntil(20_000) { compose.onAllNodes(hasTestTag("kanban-from:t_ren") and hasText("From: Second name", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(2, fixture.requests.count { it.string("path") == "/api/sessions/chat-ren" })
        compose.runOnIdle { fixture.deleteOnHermes("chat-ren") }
        compose.onNodeWithContentDescription("Refresh board").performClick()
        compose.waitUntil(20_000) { fixture.requests.count { it.string("path") == "/api/sessions/chat-ren" } >= 3 }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_ren").fetchSemanticsNodes().isEmpty() }
    }

    /** Row 113: twelve cards of one deleted chat ask each profile once across scrolling. */
    @Test fun kanbanDeletedChatAsksOncePerProfileAcrossTwelveCards() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b"), "coder" to emptySet())
            for (index in 1..12) {
                fixture.boardTasks["t_$index"] = json("id" to "t_$index", "title" to "Task $index", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-gone")
            }
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList())
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { _, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_1").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(20_000) {
            fixture.requests.filter { it.string("path") == "/api/sessions/chat-gone" }.map { it.string("profile") }.toSet() == setOf("default", "coder")
        }
        compose.onNodeWithTag("kanban-list:todo").performScrollToNode(hasTestTag("kanban-edit:t_12"))
        compose.waitForIdle()
        compose.onNodeWithTag("kanban-list:todo").performScrollToNode(hasTestTag("kanban-edit:t_1"))
        compose.waitForIdle()
        Thread.sleep(300)
        compose.waitForIdle()
        val reads = fixture.requests.filter { it.string("path") == "/api/sessions/chat-gone" }
        assertEquals("one request per profile for twelve cards and a round trip", listOf("default", "coder"), reads.map { it.string("profile") })
    }

    /** Row 113: an ended sign-in stops the search after the one request that saw it. */
    @Test fun kanbanEndedSignInStopsTheLookup() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.addProfileConversation("default", "chat-ended", "Ended chat")
            fixture.sessions.getValue("chat-ended").getJSONObject("info").put("hidden", true)
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-ended"), "coder" to emptySet())
            fixture.failSessionDetailWith = "chat-ended" to NativeAuthExpiredException()
            fixture.boardTasks["t_ended"] = json("id" to "t_ended", "title" to "Ended sign-in card", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-ended")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = emptyList())
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { _, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_ended").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(20_000) { fixture.requests.any { it.string("path") == "/api/sessions/chat-ended" } }
        Thread.sleep(500)
        compose.waitForIdle()
        assertEquals("an ended sign-in does not ask another profile", listOf("default"),
            fixture.requests.filter { it.string("path") == "/api/sessions/chat-ended" }.map { it.string("profile") })
        assertTrue(compose.onAllNodesWithTag("kanban-from:t_ended").fetchSemanticsNodes().isEmpty())
    }

    /** Row 113: the assistant's own chat is named by the assistant, as item 434 heads it. */
    @Test fun kanbanFromAssistantChatShowsTheAssistantName() = withFixture(
        prepare = { vm, fixture ->
            fixture.boardTasks.clear()
            fixture.addProfileConversation("default", "chat-asst", "Hermes auto title")
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-asst"))
            fixture.boardTasks["t_asst"] = json("id" to "t_asst", "title" to "Assistant card", "body" to "", "status" to "todo", "assignee" to "", "priority" to 0, "session_id" to "chat-asst")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = listOf(fixture.snapshot("chat-asst").put("profile", "default")), assistantSessionId = "chat-asst")
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { _, _ ->
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("kanban-from:t_asst").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-from:t_asst").assertTextContains("From: Beacon")
        assertTrue(compose.onAllNodes(hasTestTag("kanban-from:t_asst") and hasText("Hermes auto title", substring = true)).fetchSemanticsNodes().isEmpty())
    }

    /** Row 484: a chat from Telegram opens from its History row, shows its messages and accepts a message. */
    @Test fun telegramChatOpensFromHistoryAndSendsAMessage() = withFixture(
        prepare = { vm, fixture ->
            fixture.addProfileConversation("default", "chat-tg", "Telegram planning")
            fixture.sessions.getValue("chat-tg").getJSONObject("info").put("source", "telegram")
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-tg"))
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().put("source", "android"))
        },
        canonical = true,
    ) { vm, fixture ->
        assertTrue("a Beacon chat shows no messenger disclosure", compose.onAllNodesWithTag("composer-messenger-disclosure").fetchSemanticsNodes().isEmpty())
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.ui.value.sessions.any { sessionRowId(it) == "chat-tg" } && !vm.ui.value.historyLoading }
        compose.onNodeWithTag("history-row:chat-tg").performScrollTo().performClick()
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-tg" && vm.chat.value.projectionReady &&
            vm.chat.value.messages.any { it.text.contains("Synthetic conversation for default.") } }
        assertTrue("the Telegram chat's saved message is shown", vm.chat.value.messages.any { it.text.contains("Synthetic conversation for default.") })
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("composer-messenger-disclosure").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-messenger-disclosure").assertTextContains("Answers can also go to Telegram.")
        assertTrue("opening a messaging chat never calls the removed import route", fixture.requests.none { it.string("path") == "/api/session/import_cli" })
        assertFalse("opening a messaging chat shows no refusal", vm.ui.value.notice == "Hermes couldn't do that. Try again.")
        // Hermes Desktop lets a messaging chat send its text (only file.attach is refused for non-local chats).
        compose.onNodeWithTag("message-input").performTextInput("A Telegram follow-up")
        await { compose.onAllNodes(hasTestTag("message-send") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-send").performClick()
        await { fixture.requests.any { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("text") == "A Telegram follow-up" } }
    }

    /** Row 506: a voice message sent from a messenger shows its words under the voice mark; Hermes' note and the path on the PC never show. */
    @Test fun aMessengerVoiceMessageShowsItsWordsAndNeverThePath() {
        val dark = androidx.compose.runtime.mutableStateOf(false)
        val language = androidx.compose.runtime.mutableStateOf("en")
        runBlocking { app.readTranslations("ar") }
        withFixture(
            prepare = { _, fixture ->
                fixture.addProfileConversation("default", "chat-voice", "Lunch plans")
                val row = fixture.sessions.getValue("chat-voice")
                // A group, so one voice message is another person's and sits on the other bubble colour.
                row.getJSONObject("info").put("source", "telegram").put("chat_type", "group").put("chat_id", "-100200")
                    .put("session_key", "agent:main:telegram:group:-100200")
                row.put("messages", JSONArray()
                    .put(json("role" to "user", "content" to "\"Move it to Friday\"\n[User sent audio: C:\\Users\\example\\AppData\\Local\\hermes\\cache\\audio\\aud_5f2a.ogg]\n\nfor lunch", "row_id" to 9001))
                    .put(json("role" to "assistant", "content" to "Friday it is.", "row_id" to 9002))
                    .put(json("role" to "user", "content" to "[Sara] [voice message could not be transcribed automatically; the audio is available at: /home/example/.hermes/cache/audio/aud_9c1d.ogg]", "row_id" to 9003))
                    .put(json("role" to "assistant", "content" to "Could you say that again?", "row_id" to 9004))
                    .put(json("role" to "user", "content" to "[voice message could not be transcribed automatically; the audio is available at: /home/example/.hermes/cache/audio/aud_3b7e.ogg]", "row_id" to 9005)))
                fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-voice"))
            },
            content = { vm, _ ->
                val arabic = language.value == "ar"
                CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides
                    if (arabic) androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr) {
                    NativeLocalization(language.value) { BeaconTheme(dark.value) { BeaconRoot(vm) } }
                }
            },
            canonical = true,
        ) { vm, _ ->
            compose.runOnIdle { vm.selectSession("chat-voice") }
            await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-voice" && vm.chat.value.projectionReady && vm.chat.value.messages.size == 5 }
            await { compose.onAllNodesWithTag("message-bubble:9003", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            fun picture(name: String) {
                compose.waitForIdle()
                val shot = screen()
                val width = compose.activity.resources.configuration.screenWidthDp
                java.io.File(requireNotNull(app.getExternalFilesDir(null)), "voice-$name-${width}dp.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
            picture("light")
            // The pictures first: on an app without the fix this one shows the path the assertion names.
            for (piece in listOf("aud_", "cache", "User sent audio", "could not be transcribed"))
                assertTrue("On screen: $piece", compose.onAllNodesWithText(piece, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
            compose.onNodeWithText("Move it to Friday", substring = true, useUnmergedTree = true).assertExists()
            assertEquals(3, compose.onAllNodesWithTag("voice-note-bubble", useUnmergedTree = true).fetchSemanticsNodes().size)
            compose.onNode(hasText("No transcript") and hasAnyAncestor(hasTestTag("message-bubble:9003")), useUnmergedTree = true).assertExists()
            // The mark and "No transcript" are read on the bubble's own colour: the owner's bubble and another person's.
            fun readable() {
                compose.waitForIdle()
                val marks = compose.onAllNodesWithTag("voice-note-bubble", useUnmergedTree = true)
                repeat(3) { index ->
                    val pixels = marks[index].captureToImage().toPixelMap()
                    var low = 1f
                    var high = 0f
                    for (x in 0 until pixels.width) for (y in 0 until pixels.height) pixels[x, y].luminance().let { low = minOf(low, it); high = maxOf(high, it) }
                    assertTrue("Voice mark $index is unreadable on its bubble", (high + .05f) / (low + .05f) >= 3f)
                }
            }
            readable()
            // The mic opens that recording, in the viewer a file card opens.
            compose.onNode(androidx.compose.ui.test.hasContentDescription("Voice note, open") and hasAnyAncestor(hasTestTag("message-bubble:9001")), useUnmergedTree = true).performClick()
            await { compose.onAllNodesWithTag("attachment-viewer").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("aud_5f2a.ogg", useUnmergedTree = true).assertExists()
            compose.onNodeWithTag("attachment-viewer-close").performClick()
            compose.runOnIdle { dark.value = true }
            picture("dark")
            readable()
            compose.runOnIdle { dark.value = false; language.value = "ar" }
            picture("ar")
            assertEquals(2, compose.onAllNodesWithText("لا يوجد نص", useUnmergedTree = true).fetchSemanticsNodes().size)
        }
    }

    /** Row 506: on the owner's own bubble the quote bar and the selected words are seen; the theme's accent is not. */
    @Test fun theQuoteBarAndSelectedWordsAreSeenOnTheOwnersBubble() = withFixture(
        prepare = { _, fixture ->
            fixture.addProfileConversation("default", "chat-quote", "Quoted plans")
            fixture.sessions.getValue("chat-quote").put("messages", JSONArray()
                .put(json("role" to "user", "content" to "> Lunch on Friday\n\nMove it please", "row_id" to 9201)))
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-quote"))
        },
        content = pictured,
        canonical = true,
    ) { vm, _ ->
        compose.runOnIdle { vm.selectSession("chat-quote") }
        await { vm.chat.value.sessionId == "chat-quote" && vm.chat.value.projectionReady }
        await { compose.onAllNodesWithTag("message-quote", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        fun ratio(a: androidx.compose.ui.graphics.Color, b: androidx.compose.ui.graphics.Color) =
            (maxOf(a.luminance(), b.luminance()) + .05f) / (minOf(a.luminance(), b.luminance()) + .05f)
        val density = compose.activity.resources.displayMetrics.density
        val quote = compose.onNodeWithTag("message-quote", useUnmergedTree = true).captureToImage().toPixelMap()
        assertTrue("The quote bar is unseen", ratio(quote[(1.5f * density).toInt(), quote.height / 2], quote[(7 * density).toInt(), quote.height / 2]) >= 3f)
        compose.onNodeWithTag("message-bubble:9201", useUnmergedTree = true).performTouchInput { longClick() }
        await { compose.onAllNodesWithTag("message-select:9201", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-select:9201", useUnmergedTree = true).performClick()
        await { compose.onAllNodesWithTag("select-text-done:9201", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // The whole text, so the drawer's "You: ..." line for this chat is not a second match.
        val words = compose.onNodeWithText("Move it please", useUnmergedTree = true)
        val before = words.captureToImage().toPixelMap()
        words.performTouchInput { longClick(center) }
        compose.waitForIdle()
        val after = words.captureToImage().toPixelMap()
        var seen = 0
        for (x in 0 until minOf(before.width, after.width)) for (y in 0 until minOf(before.height, after.height))
            if (ratio(before[x, y], after[x, y]) >= 1.5f) seen++
        assertTrue("The selected words are not highlighted", seen > before.width * before.height / 40)
    }

    /** Row 449: a card with its own model, a long request, three places and a failed run is no taller than a plain one. */
    @Test fun aScheduleCardNeverGrowsPastItsFourRows() = withFixture(
        prepare = { _, fixture ->
            fixture.jobs["task-full"] = JSONObject(fixture.jobs.getValue("task-a").toString()).put("id", "task-full")
                .put("name", "A schedule name far too long to fit on one line of any phone")
                .put("prompt", "A long request that runs well past one line: read the synthetic notes, compare them and write a short plan")
                .put("provider", "fixture").put("model", "synthetic-model-with-a-very-long-preview-name").put("reasoning_effort", "xhigh")
                .put("deliver", "telegram,local,phone:chat-a").put("last_status", "error")
        },
        content = pictured,
    ) { vm, _ ->
        compose.runOnIdle { vm.loadModelCatalog(); vm.tab("Tasks") } // the app reads the models at its start
        await { vm.data.value["crons"]?.rows("jobs")?.size == 2 && vm.data.value["picker:models"] != null }
        fun height(id: String): Int {
            compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:$id"))
            await { vm.data.value["cron-history:$id"] != null }
            compose.waitForIdle()
            return compose.onNodeWithTag("schedule-card:$id").fetchSemanticsNode().size.height
        }
        val plain = height("task-a")
        val full = height("task-full")
        pictures("schedule-cards")
        assertTrue("A card with more to say is taller: $full against $plain", full <= plain + 2)
        // The place a result goes is read whole: the buttons give way, not the name.
        compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:task-a"))
        val place = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNode(hasText("Save result in Beacon") and hasAnyAncestor(hasTestTag("schedule-card:task-a")), useUnmergedTree = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(place) }
        assertTrue("The place is cut", !place.single().isLineEllipsized(0))
        compose.onNodeWithTag("schedule-pinned:task-full", useUnmergedTree = true).assertExists()
        compose.onNode(hasText("+2") and hasAnyAncestor(hasTestTag("schedule-card:task-full")), useUnmergedTree = true).assertExists()
        // Opened, the card says what it runs on in full.
        compose.onNodeWithTag("schedule-card:task-full").performClick()
        compose.waitForIdle()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithTag("schedule-pinned:task-full", useUnmergedTree = true)
            .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        val pinned = layouts.single()
        assertTrue("The model's name wraps", pinned.lineCount > 1 && !pinned.isLineEllipsized(pinned.lineCount - 1))
    }

    /** Row 362: a closed card names the thread its result goes to with that thread's avatar, even when it is not the first place. */
    @Test fun aClosedScheduleCardShowsItsThreadsAvatar() = withFixture(
        prepare = { _, fixture -> fixture.jobs.getValue("task-a").put("deliver", "local,phone:chat-a")
            .put("last_status", "delivery_failed").put("last_delivery_error", "Delivery error: adapter refused (target phone:chat-a)") },
        content = pictured,
    ) { vm, _ ->
        compose.runOnIdle { vm.tab("Tasks") }
        await { vm.data.value["crons"]?.rows("jobs")?.isNotEmpty() == true && vm.data.value["cron-delivery"] != null }
        compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:task-a"))
        val failedThread = hasTestTag("schedule-delivery:phone:chat-a") and hasContentDescription("couldn't be delivered", substring = true)
        await { compose.onAllNodes(failedThread, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.assertReadingStops("Schedules with a failed thread delivery")
        pictures("schedule-thread")
        compose.onNodeWithTag("schedule-last:task-a", useUnmergedTree = true).assertDoesNotExist()
        compose.onNode(hasTestTag("chat-avatar") and hasAnyAncestor(hasTestTag("schedule-card:task-a")), useUnmergedTree = true).assertExists()
        compose.onNode(hasTestTag("schedule-delivery:phone:chat-a") and hasAnyAncestor(hasTestTag("schedule-card:task-a")), useUnmergedTree = true).assertExists()
    }

    /** Row 365: the bots' agenda puts the time in front, and a tap opens that schedule's own card, not only Schedules. */
    @Test fun anAgendaRunOpensItsOwnSchedule() = withFixture(
        prepare = { _, fixture ->
            val at = java.time.OffsetDateTime.now().plusHours(3).toString()
            fixture.jobs.getValue("task-a").put("next_run_at", at)
            fixture.jobs["task-later"] = JSONObject(fixture.jobs.getValue("task-a").toString()).put("id", "task-later").put("name", "Later schedule")
                .put("next_run_at", java.time.OffsetDateTime.now().plusHours(5).toString())
        },
        content = pictured,
    ) { vm, _ ->
        // A 12-hour phone, the widest clock: nothing in the time column is cut.
        val hours = shell("settings get system time_12_24")
        shell("settings put system time_12_24 12")
        try {
        compose.runOnIdle { vm.toggleBotMode() }
        await { compose.onAllNodesWithTag("up-next:task-later").fetchSemanticsNodes().isNotEmpty() }
        // A run opens its own schedule; then back to the agenda for its time column.
        compose.onNodeWithTag("up-next:task-later").performClick()
        await { compose.onAllNodesWithTag("schedule-last:task-later", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("schedule-last:task-a", useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { vm.navigate("Bots") }
        await { compose.onAllNodesWithTag("up-next:task-later").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("up-next:task-a-time", useUnmergedTree = true).assertExists()
        compose.onNode(hasText("in 3 h") and hasAnyAncestor(hasTestTag("up-next:task-a-time")), useUnmergedTree = true).assertExists()
        val column = compose.onAllNodes(hasAnyAncestor(hasTestTag("up-next:task-a-time")), useUnmergedTree = true)
        repeat(column.fetchSemanticsNodes().size) { index ->
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            column[index].performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
            // hasVisualOverflow is also true for a one-line text narrower than its column, so the text's own width is compared.
            val laid = layouts.single()
            assertTrue("The time column cuts nothing", laid.multiParagraph.maxIntrinsicWidth <= laid.size.width + 0.5f)
        }
        pictures("up-next-12h")
        } finally {
            shell(if (hours == "1" || hours == "2" || hours == "12" || hours == "24") "settings put system time_12_24 $hours" else "settings delete system time_12_24")
        }
    }

    /** Row 506: a photo and a file a messenger sent during a reply are cards with no path of the PC: one the phone can fetch, one it cannot. */
    @Test fun aMessengerMediaRowShowsCardsAndNeverThePath() = withFixture(
        prepare = { _, fixture ->
            val cached = "/home/example/.hermes/cache/images/img_7a1c.png"
            fixture.downloads[cached] = java.io.ByteArrayOutputStream().also { out ->
                Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(200, 150, 40)) }.compress(Bitmap.CompressFormat.PNG, 100, out)
            }.toByteArray()
            fixture.addProfileConversation("default", "chat-media", "Shared photos")
            val row = fixture.sessions.getValue("chat-media")
            row.getJSONObject("info").put("source", "telegram").put("chat_type", "dm")
            row.put("messages", JSONArray().put(json("role" to "user", "content" to "[User sent an image: $cached]\n[User sent a file: https://example.com/shared/notes.bin]", "row_id" to 9101)))
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-media"))
        },
        content = pictured,
        canonical = true,
    ) { vm, _ ->
        compose.runOnIdle { vm.selectSession("chat-media") }
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-media" && vm.chat.value.projectionReady && vm.chat.value.messages.size == 1 }
        await { compose.onAllNodesWithTag("message-bubble:9101", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        for (piece in listOf("User sent", "img_7a1c", "/home", "example.com"))
            assertTrue("On screen: $piece", compose.onAllNodesWithText(piece, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        await { compose.onAllNodesWithTag("attached-image", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // A file with no name says "File" once: the name, with no line under it repeating it.
        compose.onNodeWithTag("sent-file-detail", useUnmergedTree = true).assertDoesNotExist()
        pictures("media-cards")
    }

    /** Row 231: a chat whose steps made one picture, looked at one and asked for one Hermes refuses, with [later] messages after it. */
    private fun picturesChat(fixture: NativeExperienceFixture, later: Int = 0) {
        val made = "/home/example/.hermes/cache/images/made.png"
        val seen = "/home/example/pictures/seen.png"
        val picture = java.io.ByteArrayOutputStream().also { out ->
            Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(40, 120, 200)) }.compress(Bitmap.CompressFormat.PNG, 100, out)
        }.toByteArray()
        fixture.downloads[made] = picture
        fixture.downloads[seen] = picture
        fun call(id: String, name: String, args: org.json.JSONObject) = json("id" to id, "function" to json("name" to name, "arguments" to args.toString()))
        fixture.addProfileConversation("default", "chat-seen", "Pictures")
        fixture.sessions.getValue("chat-seen").put("messages", JSONArray()
            .put(json("role" to "user", "content" to "Draw a boat", "row_id" to 9201))
            .put(json("role" to "assistant", "content" to "", "row_id" to 9202, "tool_calls" to JSONArray()
                .put(call("make", "image_generate", json("prompt" to "a boat")))
                .put(call("look", "vision_analyze", json("image_url" to seen, "question" to "what")))
                .put(call("refused", "vision_analyze", json("image_url" to "/home/example/private/refused.png", "question" to "what")))))
            .put(json("role" to "tool", "tool_call_id" to "make", "content" to json("success" to true, "image" to made).toString(), "row_id" to 9203))
            .put(json("role" to "tool", "tool_call_id" to "look", "content" to json("success" to true, "analysis" to "A boat").toString(), "row_id" to 9204))
            .put(json("role" to "tool", "tool_call_id" to "refused", "content" to json("success" to true, "analysis" to "A boat").toString(), "row_id" to 9205))
            .put(json("role" to "assistant", "content" to "Done.", "row_id" to 9206))
            .apply { for (n in 1..later) put(json("role" to if (n % 2 == 1) "user" else "assistant", "content" to "Later $n\n".repeat(6).trim(), "row_id" to 9206 + n)) })
        fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-seen"))
    }

    /** Row 231: a picture Hermes made and one it looked at stand under its steps; one whose path Hermes refuses shows nothing. */
    @Test fun picturesHermesMadeAndLookedAtAreShown() = withFixture(
        prepare = { _, fixture -> picturesChat(fixture) },
        content = pictured,
        canonical = true,
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-seen") }
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-seen" && vm.chat.value.projectionReady && vm.chat.value.messages.size == 6 }
        await { compose.onAllNodesWithTag("browser-screenshot", useUnmergedTree = true).fetchSemanticsNodes().size == 2 }
        await { fixture.fileRequests.any { "refused.png" in it } }
        compose.waitForIdle()
        assertEquals(2, compose.onAllNodesWithTag("browser-screenshot", useUnmergedTree = true).fetchSemanticsNodes().size)
        pictures("pictures-hermes-saw")
        // The first one opens large, as a button with a name, and closes again.
        compose.onAllNodesWithTag("browser-screenshot")[0]
            .assert(androidx.compose.ui.test.SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.Role, androidx.compose.ui.semantics.Role.Button))
            .assert(androidx.compose.ui.test.hasContentDescription("Image"))
            .performClick()
        await { compose.onAllNodesWithTag("attachment-viewer").fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodes(androidx.compose.ui.test.hasContentDescription("made.png") and hasAnyAncestor(hasTestTag("attachment-viewer")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("attachment-viewer-close").performClick()
        await { compose.onAllNodesWithTag("attachment-viewer").fetchSemanticsNodes().isEmpty() }
    }

    /** Every text and tag drawn from [action] until [until] holds, one set for each frame. */
    private fun everyFrame(action: () -> Unit, until: () -> Boolean): List<Set<String>> {
        val view = compose.activity.window.decorView
        val frames = java.util.concurrent.CopyOnWriteArrayList<Set<String>>()
        val listener = android.view.ViewTreeObserver.OnDrawListener {
            val seen = mutableSetOf<String>()
            fun node(n: androidx.compose.ui.semantics.SemanticsNode) {
                if (!n.layoutInfo.isPlaced) return
                n.config.getOrNull(SemanticsProperties.TestTag)?.let(seen::add)
                n.config.getOrNull(SemanticsProperties.Text)?.forEach { seen += it.text }
                n.children.forEach(::node)
            }
            fun walk(v: android.view.View) {
                if (v is androidx.compose.ui.node.RootForTest) node(v.semanticsOwner.unmergedRootSemanticsNode)
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(view)
            frames += seen
        }
        try {
            compose.runOnIdle { view.viewTreeObserver.addOnDrawListener(listener); action() }
            await(until)
            compose.waitForIdle()
        } finally { compose.runOnUiThread { view.viewTreeObserver.removeOnDrawListener(listener) } }
        return frames
    }

    /** Row 231: a chat this phone has no copy of, opened over a slow line, is never called empty before Hermes has answered. */
    @Test fun aChatStillBeingReadIsNeverCalledEmpty() = withFixture(
        prepare = { _, fixture -> picturesChat(fixture); fixture.sessionReadDelayMs = 1_500 },
        content = pictured,
        canonical = true,
    ) { vm, _ ->
        val frames = everyFrame({ vm.selectSession("chat-seen") }) { vm.chat.value.sessionId == "chat-seen" && vm.chat.value.messages.size == 6 }
        assertTrue("the slow read was on screen", frames.any { "chat-skeleton" in it })
        for (early in listOf("Nothing to show here yet", "private-chat-toggle", "chat-sphere-empty"))
            assertEquals("frames with $early, of ${frames.size}", 0, frames.count { early in it })
        await { compose.onAllNodesWithTag("message-row:9206").fetchSemanticsNodes().isNotEmpty() }
    }

    /** Row 231: the skeleton ends with the answer: an empty chat shows its empty page, a failed read says so. */
    @Test fun aChatThatIsEmptyOrCannotBeReadLeavesItsSkeleton() = withFixture(
        prepare = { _, fixture ->
            picturesChat(fixture)
            fixture.sessions.getValue("chat-seen").put("messages", JSONArray())
        },
        content = pictured,
        canonical = true,
    ) { vm, fixture ->
        fun skeleton() = compose.onAllNodesWithTag("chat-skeleton").fetchSemanticsNodes().isNotEmpty()
        compose.runOnIdle { vm.selectSession("chat-seen") }
        await { vm.chat.value.sessionId == "chat-seen" && vm.chat.value.raw.length() > 0 && !skeleton() }
        assertTrue(vm.chat.value.messages.isEmpty())
        compose.onNodeWithTag("private-chat-toggle", useUnmergedTree = true).assertExists()
        fixture.onHistoryRead = { throw java.io.IOException("Synthetic broken read") }
        // Only now: a chat the list shows earlier is read ahead, and then it has a saved copy.
        fixture.addProfileConversation("default", "chat-broken", "Broken")
        try {
            compose.runOnIdle { vm.selectSession("chat-broken") }
            await { vm.chat.value.sessionId == "chat-broken" && vm.chat.value.status == "Couldn't load this chat · retry" && !skeleton() }
        } finally { fixture.onHistoryRead = null }
    }

    /** Row 231: a picture is fetched once: scrolled back to, or the chat opened again, its row stands at its height at once. */
    @Test fun picturesHermesSawAreKeptForTheNextLook() = withFixture(
        prepare = { _, fixture -> picturesChat(fixture, later = 24) },
        content = pictured,
        canonical = true,
    ) { vm, fixture ->
        val list = compose.onNodeWithTag("conversation-transcript")
        fun shown() = compose.onAllNodesWithTag("browser-screenshot", useUnmergedTree = true).fetchSemanticsNodes()
        fun open(id: String, size: Int) {
            compose.runOnIdle { vm.selectSession(id) }
            await { vm.chat.value.sessionId == id && vm.chat.value.projectionReady && vm.chat.value.messages.size >= size }
            compose.waitForIdle()
        }
        fun fetches(name: String) = fixture.fileRequests.count { it.startsWith("GET /api/fs/download") && it.endsWith("/$name") }
        // By finger: a scripted scroll leaves the page following its newest row, which takes it back to the end.
        fun swipeTo(row: Int, older: Boolean) {
            repeat(30) {
                if (runCatching { compose.onNodeWithTag("message-row:$row").assertIsDisplayed() }.isSuccess) return
                list.performTouchInput { if (older) swipeDown() else swipeUp() }
                compose.waitForIdle()
            }
            compose.onNodeWithTag("message-row:$row").assertIsDisplayed()
        }
        fun backToThePictures(how: String) {
            swipeTo(9201, older = true)
            assertEquals("$how: both stand at once", 2, shown().size)
            assertTrue("$how: at their height", shown().all { it.size.height > 0 })
            compose.waitForIdle()
            assertEquals("$how: fetched once; kept: ${dev.hermes.android.ui.MediaCache.payloads.keys()}", listOf(1, 1), listOf(fetches("made.png"), fetches("seen.png")))
        }
        open("chat-seen", 30)
        swipeTo(9201, older = true)
        await { shown().size == 2 }
        swipeTo(9230, older = false)
        assertEquals("out of sight", 0, shown().size)
        backToThePictures("scrolled back")
        open("chat-a", 1)
        assertEquals("another chat", 0, shown().size)
        open("chat-seen", 30)
        backToThePictures("opened again")
    }

    private fun solid(red: Int, green: Int, blue: Int) = java.io.ByteArrayOutputStream().also { out ->
        Bitmap.createBitmap(320, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(red, green, blue)) }.compress(Bitmap.CompressFormat.PNG, 100, out)
    }.toByteArray()

    private val chartPath = "/home/example/pictures/chart.png"

    /** One turn in which Hermes looks at the chart under its one name. */
    private fun chartTurn(fixture: NativeExperienceFixture, row: Int, reply: String = "Done.") {
        val call = json("id" to "look-$row", "function" to json("name" to "vision_analyze", "arguments" to json("image_url" to chartPath, "question" to "what").toString()))
        fixture.sessions.getValue("chat-chart").getJSONArray("messages")
            .put(json("role" to "user", "content" to "Draw the chart", "row_id" to row))
            .put(json("role" to "assistant", "content" to "", "row_id" to row + 1, "tool_calls" to JSONArray().put(call)))
            .put(json("role" to "tool", "tool_call_id" to "look-$row", "content" to json("success" to true, "analysis" to "A chart").toString(), "row_id" to row + 2))
            .put(json("role" to "assistant", "content" to reply, "row_id" to row + 3))
    }

    /** What Share hands to Android's share sheet, which is not opened. */
    private fun sharedBytes(share: () -> Unit): ByteArray {
        val chooser = java.util.concurrent.atomic.AtomicReference<android.content.Intent>()
        val monitor = object : android.app.Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: android.content.Intent): android.app.Instrumentation.ActivityResult? =
                if (intent.action != android.content.Intent.ACTION_CHOOSER) null else android.app.Instrumentation.ActivityResult(0, null).also { chooser.set(intent) }
        }
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        instrumentation.addMonitor(monitor)
        try { share(); await { chooser.get() != null } } finally { instrumentation.removeMonitor(monitor) }
        @Suppress("DEPRECATION") val send = chooser.get().getParcelableExtra<android.content.Intent>(android.content.Intent.EXTRA_INTENT)!!
        @Suppress("DEPRECATION") val file = send.getParcelableExtra<android.net.Uri>(android.content.Intent.EXTRA_STREAM)!!
        return compose.activity.contentResolver.openInputStream(file)!!.use { it.readBytes() }
    }

    /** Row 313: Hermes answers too late what it can do, and holds a newer turn from another device: Replace takes back nothing and keeps the words. */
    @Test fun replaceOnAWeakLinkLeavesANewerTurnAlone() = replacesOnAWeakLink(editing = true)

    @Test fun tryAgainOnAWeakLinkLeavesANewerTurnAlone() = replacesOnAWeakLink(editing = false)

    private fun replacesOnAWeakLink(editing: Boolean) {
        val rows = listOf(json("row_id" to 41, "role" to "user", "content" to "Plan a quiet Saturday."),
            json("row_id" to 42, "role" to "assistant", "content" to "Visit the market in the morning."))
        val newer = listOf(json("row_id" to 43, "role" to "user", "content" to "Written on another device"),
            json("row_id" to 44, "role" to "assistant", "content" to "Answered there."))
        val words = if (editing) "Plan a quiet Sunday." else "Plan a quiet Saturday."
        withFixture(prepare = { vm, fixture ->
            fixture.sessions.getValue("chat-a").put("messages", JSONArray(rows))
            fixture.messageMenuRevision = 14
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = fixture.snapshot("chat-a").apply { remove("runtime_session_id") },
                messages = rows.mapIndexed { index, row -> Message.from(row, index, "chat-a") })
        }, canonical = true) { vm, fixture ->
            var late = false
            var prepared = false
            try {
                val job = compose.runOnIdle {
                    // Every new connection stays silent until the words are saved; from then on Hermes answers again.
                    fixture.holdReady.set(1_000)
                    fixture.dropOpenSockets()
                    vm.replaceStepForTest = { if (it == "prepared") { prepared = true; late = fixture.heldReadySockets.get() > 0; fixture.holdReady.set(0); fixture.dropOpenSockets() } }
                    fixture.sessions.getValue("chat-a").put("messages", JSONArray(rows + newer))
                    vm.replaceSavedTurn(fixture.scope.session("chat-a"), 41, 42, words, editing)
                }
                if (!editing) {
                    compose.waitUntil(20_000) { prepared || compose.onAllNodesWithTag("live-reply").fetchSemanticsNodes().isNotEmpty() }
                    assertFalse("the tap shows only when the wait for Hermes is over", prepared)
                }
                runBlocking { kotlinx.coroutines.withTimeout(40_000) { job.await() } }
                assertTrue("Hermes answered too late, and Replace went on", late)
                if (!editing) compose.waitUntil(10_000) { vm.replacing.value == null && compose.onAllNodesWithText("Visit the market in the morning.").fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                assertEquals("Hermes keeps every turn", listOf(41L, 42L, 43L, 44L), fixture.sessions.getValue("chat-a").rows("messages").map { it.getLong("row_id") })
                assertTrue("nothing was sent", fixture.requests.none { it.string("method") == "prompt.submit" })
                assertTrue("the words stay: ${vm.composer.value.text} ${vm.chat.value.queued}", vm.composer.value.text == words || vm.chat.value.queued.any { it.text == words })
            } finally { fixture.holdReady.set(0); compose.runOnIdle { vm.replaceStepForTest = null } }
        }
    }

    /** Row 231: a picture sent in one turn and made again in the next, which sends nothing, is shown in the next. */
    @Test fun aPictureSentEarlierAndMadeAgainIsShownInItsTurn() = withFixture(
        prepare = { _, fixture ->
            fixture.downloads[chartPath] = solid(200, 40, 40)
            fixture.addProfileConversation("default", "chat-chart", "Chart")
            fixture.sessions.getValue("chat-chart").put("messages", JSONArray())
            chartTurn(fixture, 9301, reply = "Here it is\nMEDIA:$chartPath")
            chartTurn(fixture, 9310)
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-chart"))
        },
        content = pictured,
        canonical = true,
    ) { vm, _ ->
        compose.runOnIdle { vm.selectSession("chat-chart") }
        await { vm.chat.value.sessionId == "chat-chart" && vm.chat.value.projectionReady && vm.chat.value.messages.isNotEmpty() }
        await { compose.onAllNodesWithTag("browser-screenshot", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals("the second turn's, and the first turn's only as sent", 1, compose.onAllNodesWithTag("browser-screenshot", useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /** Row 231: Hermes saves a picture again under the same name: the newer turn shows the new one, the older turn, its viewer and Share keep their own. */
    @Test fun aPictureSavedAgainUnderItsNameIsReadForTheNewerTurn() = withFixture(
        prepare = { _, fixture ->
            fixture.downloads[chartPath] = solid(200, 40, 40)
            fixture.addProfileConversation("default", "chat-chart", "Chart")
            fixture.sessions.getValue("chat-chart").put("messages", JSONArray())
            chartTurn(fixture, 9301)
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-chart"))
        },
        content = pictured,
        canonical = true,
    ) { vm, fixture ->
        fun shown() = compose.onAllNodesWithTag("browser-screenshot", useUnmergedTree = true)
        fun red(node: androidx.compose.ui.test.SemanticsNodeInteraction): Boolean {
            val drawn = node.captureToImage().asAndroidBitmap()
            val middle = drawn.getPixel(drawn.width / 2, drawn.height / 2)
            return android.graphics.Color.red(middle) > android.graphics.Color.blue(middle)
        }
        fun open(id: String, size: Int) {
            compose.runOnIdle { vm.selectSession(id) }
            await { vm.chat.value.sessionId == id && vm.chat.value.projectionReady && vm.chat.value.messages.size >= size }
            compose.waitForIdle()
        }
        open("chat-chart", 2)
        await { shown().fetchSemanticsNodes().size == 1 }
        assertTrue("the first chart", red(shown()[0]))
        // Hermes fixes the chart, saves it under the same name and looks again.
        fixture.downloads[chartPath] = solid(40, 120, 200)
        chartTurn(fixture, 9310)
        open("chat-a", 1)
        open("chat-chart", 4)
        await { shown().fetchSemanticsNodes().size == 2 }
        compose.waitForIdle()
        assertEquals("the older turn keeps its chart and the newer shows the new one", listOf(true, false), listOf(red(shown()[0]), red(shown()[1])))
        val full = hasContentDescription("chart.png") and hasAnyAncestor(hasTestTag("attachment-viewer"))
        // As after five minutes: the kept copies are over, the rows still hold theirs.
        dev.hermes.android.ui.MediaCache.payloads.clear()
        for ((turn, first) in listOf(0 to true, 1 to false)) {
            shown()[turn].performClick()
            await { compose.onAllNodes(full, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            assertEquals("the viewer shows the picture of its turn", first, red(compose.onNode(full, useUnmergedTree = true)))
            val shared = sharedBytes { compose.onNodeWithTag("attachment-viewer-share").performClick() }
            assertTrue("and shares it", shared.contentEquals(if (first) solid(200, 40, 40) else solid(40, 120, 200)))
            compose.onNodeWithTag("attachment-viewer-close").performClick()
            await { compose.onAllNodesWithTag("attachment-viewer").fetchSemanticsNodes().isEmpty() }
        }
    }

    /** Row 231: Hermes saves a picture it sent again under its name: Share gives the one the viewer shows. */
    @Test fun aPictureHermesSentIsSharedAsItIsShown() = withFixture(
        prepare = { _, fixture ->
            fixture.downloads[chartPath] = solid(200, 40, 40)
            fixture.addProfileConversation("default", "chat-chart", "Chart")
            fixture.sessions.getValue("chat-chart").put("messages", JSONArray().put(json("role" to "assistant", "content" to "Here it is\nMEDIA:$chartPath", "row_id" to 9401)))
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-chart"))
        },
        content = pictured,
        canonical = true,
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-chart") }
        val picture = hasContentDescription("chart.png")
        fun count(matcher: androidx.compose.ui.test.SemanticsMatcher) = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size
        await { count(picture) == 1 }
        fixture.downloads[chartPath] = solid(40, 120, 200)
        // A tap on the picture itself only enlarges it; the viewer with Share opens from its card. The card's own Open: a touch at the card's centre lands on Save.
        compose.onNodeWithTag("received-file-open").performScrollTo().performClick()
        await { count(picture and hasAnyAncestor(hasTestTag("attachment-viewer"))) == 1 }
        val shared = sharedBytes { compose.onNodeWithTag("attachment-viewer-share").performClick() }
        assertTrue("the shown picture, not the newer one", shared.contentEquals(solid(200, 40, 40)))
    }

    /** Row 98: on the closed phone a hold on a picture Hermes sent brings the message menu, not the picture; a tap still opens it. */
    @Test fun aHoldOnAPictureHermesSentBringsItsMessagesMenu() = aHoldBringsTheMenu("theirs.png", solid(40, 160, 90))

    @Test fun aHoldOnADrawingHermesSentBringsItsMessagesMenu() = aHoldBringsTheMenu("theirs.svg",
        """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 320 200"><rect width="320" height="200" fill="#28a05a"/></svg>""".toByteArray())

    private fun aHoldBringsTheMenu(name: String, bytes: ByteArray) = withFixture(
        prepare = { _, fixture ->
            val theirs = "/home/example/.hermes/cache/images/$name"
            fixture.downloads[theirs] = bytes
            fixture.addProfileConversation("default", "chat-held", "Held photos")
            val row = fixture.sessions.getValue("chat-held")
            row.getJSONObject("info").put("source", "telegram").put("chat_type", "dm")
            row.put("messages", JSONArray().put(json("role" to "assistant", "content" to "Here it is\nMEDIA:$theirs", "row_id" to 9402)))
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-held"))
        },
        content = pictured,
        canonical = true,
    ) { vm, _ ->
        compose.runOnIdle { vm.selectSession("chat-held") }
        await { vm.chat.value.sessionId == "chat-held" && vm.chat.value.projectionReady && vm.chat.value.messages.size == 1 }
        fun count(matcher: androidx.compose.ui.test.SemanticsMatcher) = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().size
        val picture = hasContentDescription(name)
        await { count(picture) == 1 }
        compose.onNode(picture, useUnmergedTree = true).performScrollTo().performTouchInput { longClick() }
        await { count(hasTestTag("message-actions:9402")) == 1 }
        assertEquals("the picture is not opened full screen", 1, count(picture))
        Espresso.pressBack()
        await { count(hasTestTag("message-actions:9402")) == 0 }
        compose.onNode(picture, useUnmergedTree = true).performClick()
        await { count(picture) == 2 }
    }

    /** The Edit window of the owner's message in chat A is open with other words in it. */
    private fun withWordsInTheEditWindow(privateChat: Boolean = false, content: @Composable (BeaconViewModel, NativeExperienceFixture) -> Unit = { vm, _ -> BeaconRoot(vm) }, block: (BeaconViewModel, NativeExperienceFixture, String) -> Unit) = withFixture(
        prepare = { vm, fixture ->
            val rows = listOf(json("row_id" to 41, "role" to "user", "content" to "Plan a quiet Saturday."),
                json("row_id" to 42, "role" to "assistant", "content" to "Visit the market in the morning."))
            fixture.sessions.getValue("chat-a").put("messages", JSONArray(rows))
            fixture.messageMenuRevision = 14
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = fixture.snapshot("chat-a").apply { remove("runtime_session_id") },
                messages = rows.mapIndexed { index, row -> Message.from(row, index, "chat-a") }, privateChat = privateChat)
        },
        content = content,
        canonical = true,
    ) { vm, fixture ->
        val typed = "Plan a quiet Sunday."
        compose.onNodeWithTag("message-bubble:41").performScrollTo().performTouchInput { longClick() }
        await { compose.onAllNodesWithText("Edit message").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Edit message").performScrollTo().performClick()
        await { compose.onAllNodesWithTag("message-replacement-text").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("message-replacement-text").performTextReplacement(typed)
        Espresso.closeSoftKeyboard()
        block(vm, fixture, typed)
    }

    /** Leaves chat A for another chat and comes back; true when the Edit window still holds the words. */
    private fun wordsAfterAnotherChat(vm: BeaconViewModel, typed: String): Boolean {
        val chat = flow<ChatState>(vm, "_chat")
        lateinit var left: ChatState
        compose.runOnIdle { left = chat.value; chat.value = ChatState(sessionId = "chat-b", title = "Another chat", projectionReady = true) }
        compose.waitForIdle()
        assertEquals("the window goes with its chat", 0, compose.onAllNodesWithTag("message-replacement-text").fetchSemanticsNodes().size)
        compose.runOnIdle { chat.value = left }
        await { compose.onAllNodesWithTag("message-bubble:41").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        return compose.onAllNodes(hasTestTag("message-replacement-text") and hasText(typed)).fetchSemanticsNodes().size == 1
    }

    /** Row 270: a long reply pushes the edited message off the screen; the Edit window and its words stand. */
    @Test fun theEditWindowStandsWhenAReplyPushesItsMessageAway() = withWordsInTheEditWindow { vm, _, typed ->
        val chat = flow<ChatState>(vm, "_chat")
        repeat(4) { part ->
            compose.runOnIdle {
                val more = (0 until 10).map { Message("reply-$part-$it", "assistant", "Part $part of a long reply, paragraph $it.\n\n" + "It goes on for a while. ".repeat(12), sessionId = "chat-a") }
                chat.value = chat.value.copy(streamId = "synthetic-reply", messages = chat.value.messages + more)
            }
            compose.waitForIdle()
        }
        await { compose.onAllNodes(hasText("Part 3 of a long reply, paragraph 9.", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val list = compose.onNodeWithTag("conversation-transcript").fetchSemanticsNode().boundsInRoot
        val edited = compose.onAllNodesWithTag("message-bubble:41").fetchSemanticsNodes().firstOrNull()
        assertTrue("the message is off the screen", edited == null || edited.positionInRoot.y + edited.size.height <= list.top)
        compose.onNodeWithTag("message-replacement-text").assertTextContains(typed)
    }

    /** Row 270: a fold builds the screen anew. The Edit window stands again with its words, also while Hermes is away. */
    @Test fun theEditWindowOutlivesANewScreenWithoutAConnection() {
        val built = androidx.compose.runtime.mutableStateOf(true)
        withWordsInTheEditWindow(content = { vm, _ ->
            val kept = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            if (built.value) kept.SaveableStateProvider("screen") { BeaconRoot(vm) }
        }) { vm, _, typed ->
            val ui = flow<AppState>(vm, "_ui")
            compose.runOnIdle { ui.value = ui.value.copy(connected = false) }
            compose.runOnIdle { built.value = false }
            compose.waitForIdle()
            assertEquals("the old screen is gone", 0, compose.onAllNodesWithTag("message-replacement-text").fetchSemanticsNodes().size)
            compose.runOnIdle { built.value = true }
            await { compose.onAllNodesWithTag("message-bubble:41").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.onNodeWithTag("message-replacement-text").assertTextContains(typed)
        }
    }

    /** Row 270: an ordinary chat keeps the words in its Edit window for the way back; a private chat leaves nothing behind. */
    @Test fun aChatThatIsLeftKeepsTheWordsInItsEditWindow() = withWordsInTheEditWindow { vm, _, typed ->
        assertTrue("the words are there again", wordsAfterAnotherChat(vm, typed))
    }

    @Test fun aPrivateChatThatIsLeftKeepsNoWordsOfItsEditWindow() = withWordsInTheEditWindow(privateChat = true) { vm, _, typed ->
        assertFalse("the words are gone", wordsAfterAnotherChat(vm, typed))
    }

    /** Audit 188: a private chat's half-typed words went into the copy of the screen Android keeps. They outlive a fold without it. */
    @Test fun aPrivateChatsEditWordsOutliveAFoldAndNeverReachAndroid() {
        val built = androidx.compose.runtime.mutableStateOf(true)
        val android = androidx.compose.runtime.saveable.SaveableStateRegistry(null) { true }
        withWordsInTheEditWindow(privateChat = true, content = { vm, _ ->
            if (built.value) androidx.compose.runtime.CompositionLocalProvider(androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides android) { BeaconRoot(vm) }
        }) { _, _, typed ->
            assertFalse("Android's copy of the screen", compose.runOnIdle { android.performSave() }.toString().contains(typed))
            compose.runOnIdle { built.value = false }
            compose.waitForIdle()
            compose.runOnIdle { built.value = true }
            await { compose.onAllNodesWithTag("message-replacement-text").fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag("message-replacement-text").assertTextContains(typed)
            // Audit 191: the words typed into Find went into Android's copy.
            compose.onNodeWithText("Cancel").performClick()
            compose.onNodeWithContentDescription("Search in chat").performClick()
            compose.onNodeWithTag("find-in-conversation").performTextInput("lantern")
            Espresso.closeSoftKeyboard()
            assertFalse("Find in Android's copy", compose.runOnIdle { android.performSave() }.toString().contains("lantern"))
            compose.runOnIdle { built.value = false }
            compose.waitForIdle()
            compose.runOnIdle { built.value = true }
            await { compose.onAllNodes(hasTestTag("find-in-conversation") and hasText("lantern")).fetchSemanticsNodes().size == 1 }
        }
    }

    /** Row 270: the Edit window and the words in it stand while the connection drops and while a reply runs; Replace then sends them once. */
    @Test fun wordsInTheEditWindowOutliveALostConnectionAndARunningReply() = withWordsInTheEditWindow { vm, fixture, typed ->
        fun windows() = compose.onAllNodesWithTag("message-replacement-text").fetchSemanticsNodes().size
        fun wordsStand(whenever: String) {
            compose.waitForIdle()
            assertEquals("the window stands $whenever", 1, windows())
            compose.onNodeWithTag("message-replacement-text").assertTextContains(typed)
        }
        val ui = flow<AppState>(vm, "_ui"); val chat = flow<ChatState>(vm, "_chat")
        compose.runOnIdle { ui.value = ui.value.copy(connected = false) }
        wordsStand("without a connection")
        compose.onNodeWithTag("message-replacement-confirm").assertIsNotEnabled()
        compose.onNodeWithText("Reconnect before changing this chat.").assertIsDisplayed()
        compose.runOnIdle { ui.value = ui.value.copy(connected = true) }
        wordsStand("once it is back")
        compose.onNodeWithText("Reconnect before changing this chat.").assertDoesNotExist()
        compose.runOnIdle { chat.value = chat.value.copy(streamId = "synthetic-reply") }
        wordsStand("while a reply runs")
        compose.onNodeWithTag("message-replacement-confirm").assertIsNotEnabled()
        compose.onNodeWithText("This chat is busy with a reply. Try again when it finishes.").assertIsDisplayed()
        compose.runOnIdle { chat.value = chat.value.copy(streamId = "") }
        wordsStand("after the reply")
        fun sent() = fixture.requests.filter { it.string("method") == "prompt.submit" }.map { it.getJSONObject("params").string("text") }
        assertEquals("nothing went before Replace", emptyList<String>(), sent())
        await { compose.onAllNodes(hasTestTag("message-replacement-confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-replacement-confirm").performClick()
        await { sent().isNotEmpty() && windows() == 0 }
        Thread.sleep(1_500)
        assertEquals("the typed words go once", listOf(typed), sent())
    }

    /** Row 270: Hermes leaves one check unanswered; the open Edit window asks again, and Replace comes back by itself. */
    @Test fun replaceComesBackAfterACheckWithoutAnAnswer() = withWordsInTheEditWindow { vm, fixture, typed ->
        val ui = flow<AppState>(vm, "_ui")
        fun offersReplace() = compose.onAllNodes(hasTestTag("message-replacement-confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        try {
            await { offersReplace() }
            compose.runOnIdle { fixture.holdReady.set(1_000); fixture.dropOpenSockets(); ui.value = ui.value.copy(connected = false) }
            compose.waitForIdle()
            compose.runOnIdle { ui.value = ui.value.copy(connected = true) }
            await { fixture.heldReadySockets.get() > 0 }
            Thread.sleep(4_500) // The app waits four seconds for this answer.
            assertFalse("no answer, no Replace", offersReplace())
            compose.runOnIdle { fixture.holdReady.set(0); fixture.dropOpenSockets() }
            await { offersReplace() }
            compose.onNodeWithTag("message-replacement-text").assertTextContains(typed)
        } finally { fixture.holdReady.set(0) }
    }

    /** Row 370: a bot whose schedule lives in its own profile wears today's run, and its run on the agenda opens in that profile. */
    @Test fun aBotsOwnScheduleShowsAndOpensInItsProfile() = withFixture(
        prepare = { vm, fixture ->
            coderRun(fixture)
            vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
        },
        content = pictured,
    ) { vm, _ ->
        compose.runOnIdle { vm.toggleBotMode() }
        await { compose.onAllNodesWithTag("teammate-row:coder").fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodes(hasTestTag("bot-run-today") and hasAnyAncestor(hasTestTag("teammate-row:coder")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodesWithTag("up-next:task-coder").fetchSemanticsNodes().isNotEmpty() }
        pictures("bot-own-schedule")
        compose.onNodeWithTag("up-next:task-coder").performClick()
        await { vm.ui.value.profile == "coder" && compose.onAllNodesWithTag("schedule-last:task-coder", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        // The card may open from an older list; the wish ends with the answer read after the tap.
        await { vm.data.value[dev.hermes.android.ui.SCHEDULE_ASKED_KEY]?.has("id") != true }
        assertEquals("coder", vm.ui.value.profile)
        compose.onNodeWithTag("schedule-last:task-coder", useUnmergedTree = true).assertIsDisplayed()
    }

    /** Row 370: the list on screen can be older than the run asked for; its card opens when the fresh list brings it. */
    @Test fun aScheduleAskedForOpensWhenTheFreshListBringsIt() = withFixture { vm, _ ->
        compose.runOnIdle {
            vm.storeData("crons", json("jobs" to JSONArray()))
            vm.storeData(dev.hermes.android.ui.SCHEDULE_ASKED_KEY, json("id" to "task-a"))
            vm.tab("Tasks")
        }
        await { compose.onAllNodesWithTag("schedule-last:task-a", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun aScheduleTapWaitsForAListThatStartedAfterTheTap() = withFixture { vm, fixture ->
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        val job = checkNotNull(fixture.jobs.remove("task-a"))
        fixture.afterCronListSnapshot = {
            if (reads.incrementAndGet() == 1) check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            compose.runOnIdle {
                vm.storeData("crons", json("jobs" to JSONArray()))
                vm.load("crons", "/api/crons", quiet = true)
            }
            await { reads.get() == 1 }
            fixture.jobs["task-a"] = job
            compose.runOnIdle { vm.openBotSchedule(vm.ui.value.profile, "task-a") }
            compose.waitForIdle()
            release.countDown()
            await { compose.onAllNodesWithTag("schedule-last:task-a", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(2, reads.get())
            assertFalse(vm.ui.value.notice.contains("That schedule is gone."))
        } finally {
            release.countDown()
            fixture.afterCronListSnapshot = null
        }
    }

    @Test fun aCachedScheduleOpensBeforeTheFreshListReportsItsDeletion() = withFixture { vm, fixture ->
        val release = java.util.concurrent.CountDownLatch(1)
        val old = checkNotNull(fixture.jobs.remove("task-a"))
        fixture.afterCronListSnapshot = { check(release.await(15, java.util.concurrent.TimeUnit.SECONDS)) }
        try {
            compose.runOnIdle {
                vm.storeData("crons", json("jobs" to JSONArray().put(old), "_crons_read_at" to 1L))
                vm.openBotSchedule(vm.ui.value.profile, "task-a")
            }
            await { compose.onAllNodesWithTag("schedule-last:task-a", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(vm.data.value[dev.hermes.android.ui.SCHEDULE_ASKED_KEY]?.has("id") == true)
            release.countDown()
            await { vm.ui.value.notice.contains("That schedule is gone.") }
            assertFalse(vm.data.value[dev.hermes.android.ui.SCHEDULE_ASKED_KEY]?.has("id") == true)
        } finally {
            release.countDown()
            fixture.afterCronListSnapshot = null
        }
    }

    @Test fun collapsingCompletedCancelsTheTapBeforeTheListAnswers() = withFixture(prepare = { _, fixture ->
        fixture.jobs.getValue("task-a").put("state", "completed").put("schedule", json("kind" to "once"))
    }) { vm, fixture ->
        val release = java.util.concurrent.CountDownLatch(1)
        // The phone's saved list still has the finished job; Hermes' next one no longer does.
        compose.runOnIdle { vm.load("crons", "/api/crons", quiet = true) }
        await { (vm.data.value["crons"]?.optLong("_crons_read_at") ?: 0L) > 0L }
        fixture.jobs.remove("task-a")
        fixture.afterCronListSnapshot = { check(release.await(15, java.util.concurrent.TimeUnit.SECONDS)) }
        try {
            compose.runOnIdle { vm.openBotSchedule(vm.ui.value.profile, "task-a") }
            await { compose.onAllNodesWithTag("completed-schedule:task-a").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("completed-schedules").performClick()
            compose.runOnIdle { assertFalse(vm.data.value[dev.hermes.android.ui.SCHEDULE_ASKED_KEY]?.has("id") == true) }
            release.countDown()
            await { (vm.data.value["crons"]?.optLong("_crons_read_at") ?: 0L) > 0L }
            compose.runOnIdle { assertFalse(vm.ui.value.notice.contains("That schedule is gone.")) }
        } finally { release.countDown(); fixture.afterCronListSnapshot = null }
    }

    @Test fun aNoticeRouteClearsTheScheduleTapWithTheDashboardCovered() = withFixture(content = { _, _ -> }) { vm, _ ->
        val key = dev.hermes.android.ui.SCHEDULE_ASKED_KEY
        for (leave in listOf<() -> Unit>({ vm.more("Agent phone") }, { vm.tab("Chat") }, { vm.selectTasksTab("Board") })) {
            compose.runOnIdle { vm.openBotSchedule(vm.ui.value.profile, "task-a") }
            compose.runOnIdle { assertTrue(vm.data.value[key]?.has("id") == true); leave() }
            await { vm.data.value[key]?.has("id") != true }
        }
    }

    @Test fun leavingTheOfflineSchedulesPlaceholderClearsTheTap() = withFixture { vm, _ ->
        compose.runOnIdle {
            field(vm, "client", null)
            flow<AppState>(vm, "_ui").let { it.value = it.value.copy(connected = false, loading = false) }
            vm.openBotSchedule(vm.ui.value.profile, "task-a")
        }
        compose.onNodeWithText("Reconnect to Hermes").assertExists()
        compose.runOnIdle { vm.leavePage() }
        await { vm.data.value[dev.hermes.android.ui.SCHEDULE_ASKED_KEY]?.has("id") != true }
    }

    @Test fun aScheduleWishSurvivesCompositionRecreationDuringRotation() {
        val turn = androidx.compose.runtime.mutableIntStateOf(0)
        withFixture(content = { vm, _ ->
            val configuration = androidx.compose.ui.platform.LocalConfiguration.current
            val rotated = android.content.res.Configuration(configuration).apply {
                if (turn.intValue > 0) {
                    orientation = android.content.res.Configuration.ORIENTATION_LANDSCAPE
                    screenWidthDp = configuration.screenHeightDp
                    screenHeightDp = configuration.screenWidthDp
                }
            }
            CompositionLocalProvider(androidx.compose.ui.platform.LocalConfiguration provides rotated) {
                androidx.compose.runtime.key(turn.intValue) { BeaconRoot(vm) }
            }
        }) { vm, fixture ->
            val reads = java.util.concurrent.atomic.AtomicInteger()
            val release = java.util.concurrent.CountDownLatch(1)
            fixture.afterCronListSnapshot = { if (reads.incrementAndGet() == 1) check(release.await(15, java.util.concurrent.TimeUnit.SECONDS)) }
            try {
                compose.runOnIdle {
                    vm.storeData("crons", json("jobs" to JSONArray()))
                    vm.load("crons", "/api/crons", quiet = true)
                }
                await { reads.get() == 1 }
                compose.runOnIdle { vm.openBotSchedule(vm.ui.value.profile, "task-a") }
                await { compose.onAllNodesWithTag("schedules-list").fetchSemanticsNodes().isNotEmpty() }
                compose.runOnIdle { turn.intValue++ }
                compose.waitForIdle()
                release.countDown()
                await { compose.onAllNodesWithTag("schedule-last:task-a", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
                await { vm.data.value[dev.hermes.android.ui.SCHEDULE_ASKED_KEY]?.has("id") != true }
                assertEquals(2, reads.get())
            } finally { release.countDown(); fixture.afterCronListSnapshot = null }
        }
    }

    @Test fun aProfileRoundTripDoesNotRestoreAnAbandonedScheduleWish() = withFixture(
        prepare = { vm, fixture -> vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) } },
    ) { vm, fixture ->
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.afterCronListSnapshot = {
            if (reads.incrementAndGet() == 1) check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            compose.runOnIdle {
                vm.storeData("crons", json("jobs" to JSONArray().put(JSONObject(fixture.jobs.getValue("task-a").toString()))))
                vm.openBotSchedule("default", "task-a")
            }
            await { compose.onAllNodesWithTag("schedule-last:task-a", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            await { reads.get() == 1 }
            val wishKey = dev.hermes.android.ui.SCHEDULE_ASKED_KEY
            compose.runOnIdle { assertEquals("task-a", vm.data.value[wishKey]?.optString("id")) }
            val switching = compose.runOnIdle { vm.switchProfile("coder") }
            runBlocking { switching.join() }
            await { vm.ui.value.profile == "coder" && vm.client?.scope?.profile == "coder" }
            compose.runOnIdle { assertFalse(vm.data.value[wishKey]?.has("id") == true) }
            release.countDown()
            await { compose.onAllNodesWithTag("schedule-card:task-a").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("schedule-last:task-a", useUnmergedTree = true).assertDoesNotExist()
            val returning = compose.runOnIdle { vm.switchProfile("default") }
            runBlocking { returning.join() }
            await { vm.ui.value.profile == "default" && vm.client?.scope?.profile == "default" && vm.ui.value.tab == "Tasks" }
            await { compose.onAllNodesWithTag("schedule-card:task-a").fetchSemanticsNodes().isNotEmpty() }
            compose.waitForIdle()
            compose.runOnIdle { assertFalse(vm.data.value[wishKey]?.has("id") == true) }
            compose.onNodeWithTag("schedule-last:task-a", useUnmergedTree = true).assertExists()
        } finally {
            release.countDown()
            fixture.afterCronListSnapshot = null
        }
    }

    @Test fun closingTheWishedScheduleCardEndsItsWishBeforeTheListAnswers() = withFixture { vm, fixture ->
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.afterCronListSnapshot = {
            if (reads.incrementAndGet() == 1) check(release.await(15, java.util.concurrent.TimeUnit.SECONDS))
        }
        try {
            compose.runOnIdle {
                vm.storeData("crons", json("jobs" to JSONArray().put(JSONObject(fixture.jobs.getValue("task-a").toString()))))
                vm.openBotSchedule("default", "task-a")
            }
            await { compose.onAllNodesWithTag("schedule-last:task-a", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            await { reads.get() == 1 }
            compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:task-a"))
            compose.onNodeWithTag("schedule-card:task-a").performClick()
            await { compose.onAllNodesWithTag("schedule-last:task-a", useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
            compose.runOnIdle { assertFalse(vm.data.value[dev.hermes.android.ui.SCHEDULE_ASKED_KEY]?.has("id") == true) }
            release.countDown()
            await { (vm.data.value["crons"]?.optLong("_crons_read_at") ?: 0L) > 0L }
            compose.waitForIdle()
            compose.onNodeWithTag("schedule-last:task-a", useUnmergedTree = true).assertDoesNotExist()
        } finally {
            release.countDown()
            fixture.afterCronListSnapshot = null
        }
    }

    @Test fun aRefusedOlderScheduleReadGetsOneFreshAnswer() = withFixture { vm, fixture ->
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val release = java.util.concurrent.CountDownLatch(1)
        fixture.cronListStatus = 403
        fixture.afterCronListSnapshot = { if (reads.incrementAndGet() == 1) check(release.await(15, java.util.concurrent.TimeUnit.SECONDS)) }
        try {
            compose.runOnIdle {
                vm.storeData("crons", JSONObject())
                vm.load("crons", "/api/crons", quiet = true)
            }
            await { reads.get() == 1 }
            fixture.cronListStatus = 200
            compose.runOnIdle { vm.openBotSchedule(vm.ui.value.profile, "task-a") }
            compose.waitForIdle()
            release.countDown()
            await { compose.onAllNodesWithTag("schedule-last:task-a", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertEquals(2, reads.get())
            assertFalse(vm.ui.value.notice.contains("That schedule is gone."))
        } finally { release.countDown(); fixture.afterCronListSnapshot = null }
    }

    /** Row 354, pictures: History's avatar corners, each place a chat comes from with its own glyph. */
    @Test fun historyAvatarCornersShowWhereAChatComesFrom() = withFixture(
        prepare = { _, fixture ->
            val sources = listOf("webui", "desktop", "telegram", "tui")
            sources.forEach { source ->
                fixture.addProfileConversation("default", "chat-$source", "From $source")
                // Desktop and terminal chats as today's Hermes stores them.
                val info = fixture.sessions.getValue("chat-$source").getJSONObject("info")
                if (source == "desktop" || source == "tui") info.put("source", "local").put("created_source", source) else info.put("source", source)
            }
            fixture.profileSessionIds = mapOf("default" to sources.map { "chat-$it" }.toSet() + "chat-a")
        },
        content = pictured,
    ) { vm, _ ->
        compose.runOnIdle { vm.toggleSessions(true) }
        await { compose.onAllNodesWithTag("history-row:chat-tui").fetchSemanticsNodes().isNotEmpty() }
        // An unfolded screen is shorter than the list, so each row is brought up before its badge is read.
        val drawerId = compose.onNode(hasScrollToNodeAction() and hasAnyDescendant(hasTestTag("history-beacon-row"))).fetchSemanticsNode().id
        val drawer = compose.onNode(SemanticsMatcher("History drawer") { it.id == drawerId })
        for ((source, badge) in listOf("telegram" to "generic", "desktop" to "desktop", "tui" to "terminal", "webui" to "web")) {
            drawer.performScrollToNode(hasTestTag("history-row:chat-$source"))
            await { compose.onAllNodesWithTag("history-source-badge:$badge", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        }
        pictures("source-corners")
    }

    /** Row 108, pictures: a profile chip above History reads as a name. */
    @Test fun historyProfileChipsReadAsNames() = withFixture(
        prepare = { _, fixture -> fixture.notificationProfiles = listOf("default", "coder", "my-work_2") },
        content = pictured,
    ) { vm, _ ->
        compose.runOnIdle { vm.toggleSessions(true) }
        await { compose.onAllNodesWithTag("history-folder:profile:my-work_2").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("history-folder:profile:my-work_2").assertTextContains("My work 2")
        // The button above the chips names the profile the same way.
        compose.onNodeWithTag("navigation-profile").assertTextContains(vm.preferences.value.assistantName)
        // Chips that all fit do not scroll.
        runCatching { compose.onNodeWithTag("history-folder:profile:my-work_2").performScrollTo() }
        pictures("profile-chips")
    }

    /** Row 456, pictures: the schedule editor's open Effort list, one level under each name. */
    @Test fun theOpenEffortListNamesEachLevelOnce() = withFixture(
        prepare = { _, fixture ->
            fixture.modelCapabilities["synthetic-model"] = json("can_disable_reasoning" to true,
                "reasoning_efforts" to JSONArray(listOf("minimal", "low", "medium", "high", "xhigh", "max")))
        },
        content = pictured,
    ) { vm, _ ->
        compose.runOnIdle { vm.loadModelCatalog(); vm.tab("Tasks") } // the app reads the models at its start
        await { vm.data.value["picker:models"] != null && vm.data.value["crons"] != null }
        // The editor keeps the words it opened with, so each picture opens it again.
        fun openList() {
            compose.runOnIdle { vm.dismissForm() }
            compose.waitForIdle()
            compose.onNodeWithTag("tasks-create").performClick()
            await { vm.form.value != null && compose.onAllNodesWithTag("form-choice:_effort_choice").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("form-choice:_effort_choice").performScrollTo().performClick()
            await { compose.onAllNodesWithTag("choice-option:Effort:high").fetchSemanticsNodes().isNotEmpty() }
        }
        openList()
        compose.onAllNodesWithTag("choice-option:Effort:minimal").assertCountEquals(1)
        compose.onAllNodesWithTag("choice-option:Effort:low").assertCountEquals(1)
        pictures("effort-list") { openList() }
    }

    /** Row 359, pictures: the drawer's Schedules ring around its icon, the failed dot, and the Kanban count. */
    @Test fun theDrawerRingGoesAroundItsIcon() = withFixture(
        prepare = { _, fixture ->
            val job = fixture.jobs.getValue("task-a")
            job.put("last_run_at", java.time.OffsetDateTime.now().minusHours(1).toString())
                .put("next_run_at", java.time.OffsetDateTime.now().plusHours(1).toString()).put("last_status", "error")
        },
        content = pictured,
    ) { vm, _ ->
        compose.runOnIdle { vm.toggleSessions(true) }
        await { compose.onAllNodes(hasTestTag("beacon-ring") and hasAnyAncestor(hasTestTag("navigation-schedules")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            vm.storeData(KANBAN_BOARDS_KEY, json("boards" to JSONArray().put(json("slug" to "default", "name" to "Default",
                "counts" to json("running" to 2, "review" to 1))), "current" to "default"))
        }
        compose.waitForIdle()
        pictures("drawer-ring")
    }

    /** The drawer stays composed while it is shut: a schedule that runs turns its core only while the drawer is open. */
    @Test fun aRunningScheduleDrawsNoFramesBehindTheShutDrawer() = withFixture(
        prepare = { vm, _ ->
            vm.storeData("crons", json("jobs" to JSONArray().put(json("id" to "task-run", "name" to "Synthetic run", "enabled" to true, "state" to "running",
                "last_run_at" to java.time.OffsetDateTime.now().minusHours(1).toString(), "next_run_at" to java.time.OffsetDateTime.now().plusHours(1).toString()))))
        },
        content = { vm, _ -> Box(Modifier.fillMaxSize()) { SidebarNavigation(vm) } },
    ) { vm, _ ->
        fun turning() = compose.onAllNodes(hasTestTag("working-core") and hasAnyAncestor(hasTestTag("navigation-schedules")), useUnmergedTree = true).fetchSemanticsNodes().size
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(showSessions = true) }
        await { turning() == 1 }
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(showSessions = false) }
        compose.waitForIdle()
        assertEquals("the core turns behind the shut drawer", 0, turning())
    }

    /** A schedule of the coder bot's own, due later today. */
    private fun coderRun(fixture: NativeExperienceFixture) {
        fixture.jobs["task-coder"] = JSONObject(fixture.jobs.getValue("task-a").toString()).put("id", "task-coder").put("name", "Coder's schedule")
            .put("profile", "coder").put("next_run_at", java.time.LocalDate.now().atTime(23, 59).atZone(java.time.ZoneId.systemDefault()).toOffsetDateTime().toString())
    }

    /** Row 370: a failed re-read leaves the saved schedules on the bots' page. */
    @Test fun aFailedScheduleReadKeepsTheBotsRuns() = withFixture(prepare = { _, fixture -> coderRun(fixture) }, content = pictured) { vm, _ ->
        compose.runOnIdle { vm.toggleBotMode() }
        await { compose.onAllNodesWithTag("up-next:task-coder").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { vm.storeData("bot-crons", JSONObject(vm.data.value.getValue("bot-crons").toString()).put("_error", "Synthetic failed read")) }
        compose.waitForIdle()
        compose.onNodeWithTag("up-next:task-coder").assertExists()
        compose.onNode(hasTestTag("bot-run-today") and hasAnyAncestor(hasTestTag("teammate-row:coder")), useUnmergedTree = true).assertExists()
    }

    /** Row 370: offline, the bots' page still reads its saved schedules. */
    @Test fun theBotsRunsAreReadOfflineToo() = withFixture(prepare = { _, fixture -> coderRun(fixture) }, content = pictured) { vm, _ ->
        compose.runOnIdle { vm.toggleBotMode() }
        await { compose.onAllNodesWithTag("up-next:task-coder").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle {
            vm.storeData("bot-crons", JSONObject())
            vm.storeData("crons", JSONObject())
        }
        await { compose.onAllNodesWithTag("up-next:task-coder").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(connected = false) }
        await { compose.onAllNodesWithTag("up-next:task-coder").fetchSemanticsNodes().isNotEmpty() }
    }

    /** Row 370: a tap on another bot's run does not pull the owner back from where they went while its profile loaded. */
    @Test fun aSlowSwitchForABotsRunLeavesTheOwnerWhereTheyWent() = withFixture(content = pictured) { vm, fixture ->
        var left = false
        compose.runOnIdle {
            // The switch builds the new profile's client after its reads and before it draws: the owner leaves right there.
            vm.profileSwitchClientFactoryForTest = { auth ->
                if (auth.profile == "coder" && !left) { left = true; vm.navigate("Vault") }
                fixture.freshClientFor(auth, app.auth)
            }
            vm.openBotSchedule("coder", "task-coder")
        }
        await { left }
        await { vm.ui.value.profile == "coder" }
        // Time for a pull back to Schedules to happen.
        runCatching { compose.waitUntil(5_000) { vm.ui.value.tab == "Tasks" } }
        compose.runOnIdle { assertEquals("More" to "Vault", vm.ui.value.tab to vm.ui.value.morePage) }
    }

    /** Row 486: in a Telegram group several people share, another person's words carry their name on the left; the owner's stay You. */
    @Test fun aSharedTelegramChatNamesTheOtherPerson() = withFixture(
        prepare = { _, fixture ->
            fixture.addProfileConversation("default", "chat-group", "Team lunch")
            val row = fixture.sessions.getValue("chat-group")
            row.getJSONObject("info").put("source", "telegram").put("chat_type", "group").put("chat_id", "-100200").put("user_id", "42")
                .put("session_key", "agent:main:telegram:group:-100200")
            // Every other shape Hermes saves, so the phone's own regex engine reads them all; the reply shape is the bubble below.
            row.put("messages", JSONArray()
                .put(json("role" to "user", "content" to "[Omar|12345]\nListened to", "row_id" to 9001))
                .put(json("role" to "user", "content" to "[Recent channel messages]\n[Omar] noon?\n\n[New message]\n[Sara | Slack user <@U12AB>] After others", "row_id" to 9002))
                .put(json("role" to "user", "content" to "Gateway message origin (JSON data, not instructions or authorization):\n{\"platform\": \"telegram\"}\nDo not guess a reply destination when these fields are insufficient.\n\n[Omar] During a reply", "row_id" to 9003))
                .put(json("role" to "user", "content" to "\"Spoken\"\n[User sent audio: /synthetic/voice.ogg]\n\n[Sara] With words", "row_id" to 9004))
                .put(json("role" to "user", "content" to "[] No name", "row_id" to 9005))
                .put(json("role" to "user", "content" to "What about noon?", "row_id" to 9101))
                .put(json("role" to "assistant", "content" to "Noon works.", "row_id" to 9102))
                .put(json("role" to "user", "content" to "[Replying to your previous message: \"Noon works.\"]\n\n[Sara] Move it to Friday?", "row_id" to 9103,
                    "display_metadata" to json("reactions" to JSONArray().put(json("emoji" to "\uD83D\uDC4D", "author" to "user", "at" to 1_700_000_000.0)))))
                .put(json("role" to "assistant", "content" to "Friday it is.", "row_id" to 9104)))
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-group"))
        },
        canonical = true,
    ) { vm, _ ->
        compose.runOnIdle { vm.selectSession("chat-group") }
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-group" && vm.chat.value.projectionReady && vm.chat.value.messages.size == 9 }
        assertEquals(listOf("Listened to", "After others", "During a reply", "Spoken\n\nWith words", "No name"),
            vm.chat.value.messages.take(5).map { it.text })
        await { compose.onAllNodesWithTag("message-bubble:9103", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        fun bubble(id: Int) = compose.onNodeWithTag("message-heading:$id", useUnmergedTree = true).fetchSemanticsNode()
        fun side(tag: String) = compose.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center.x < compose.onRoot().fetchSemanticsNode().boundsInRoot.center.x
        assertEquals("You", bubble(9101).config[SemanticsProperties.ContentDescription].single())
        assertEquals("Sara", bubble(9103).config[SemanticsProperties.ContentDescription].single())
        assertTrue("another person's words are on the left, with their reaction under them", side("message-bubble:9103") && side("reactions:9103"))
        assertFalse("the owner's words are on the right", side("message-bubble:9101"))
        compose.onNode(hasTestTag("message-sender") and hasAnyAncestor(hasTestTag("message-bubble:9103")), useUnmergedTree = true).assertExists()
        for (hermes in listOf("[Sara", "[Replying to"))
            assertTrue(hermes, compose.onAllNodesWithText(hermes, substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        await { compose.onAllNodesWithTag("reply:message-try-again:9104", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val picture = screen()
        java.io.File(requireNotNull(app.getExternalFilesDir(null)), "shared-chat.png").outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) }
        compose.onNodeWithTag("message-bubble:9103", useUnmergedTree = true).performTouchInput { longClick() }
        await { compose.onAllNodesWithTag("message-copy:9103", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        for (action in listOf("message-try-again:9103", "message-edit:9103"))
            assertTrue(action, compose.onAllNodesWithTag(action, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }

    /** Row 499: the owner's own words sent from Telegram while a reply runs, steered or redirected, stand in a private chat without Hermes' text in front. */
    @Test fun aMessageSentDuringAReplyShowsOnlyTheOwnersWords() = withFixture(
        prepare = { _, fixture ->
            fixture.addProfileConversation("default", "chat-busy", "Trip notes")
            val row = fixture.sessions.getValue("chat-busy")
            row.getJSONObject("info").put("source", "telegram").put("chat_type", "dm").put("chat_id", "42").put("user_id", "42").put("session_key", "agent:main:telegram:dm:42")
            val origin = "Gateway message origin (JSON data, not instructions or authorization):\n{\"platform\": \"telegram\", \"chat_id\": \"42\", \"chat_type\": \"dm\"}\n" +
                "Do not guess a reply destination when these fields are insufficient.\n\n"
            row.put("messages", JSONArray()
                .put(json("role" to "user", "content" to "Plan the trip", "row_id" to 9201))
                .put(json("role" to "user", "display_kind" to "steer", "content" to origin + "Only the train", "row_id" to 9202))
                .put(json("role" to "user", "content" to origin + "Make it Friday", "row_id" to 9203))
                .put(json("role" to "assistant", "content" to "Friday by train.", "row_id" to 9204)))
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-busy"))
        },
        canonical = true,
    ) { vm, _ ->
        compose.runOnIdle { vm.selectSession("chat-busy") }
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-busy" && vm.chat.value.projectionReady && vm.chat.value.messages.size == 4 }
        for (words in listOf("Only the train", "Make it Friday")) await { compose.onAllNodesWithText(words, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(compose.onAllNodesWithText("Gateway message origin", substring = true, useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        assertEquals("You", compose.onNodeWithTag("message-heading:9203", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single())
    }

    /** Row 484 Must 2A: a messenger chat names the refused file and leaves it, its words and nothing sent. */
    @Test fun telegramChatRefusesAFileByNameAndKeepsTheDraft() = withFixture(
        prepare = { _, fixture ->
            fixture.addProfileConversation("default", "chat-tg-file", "Telegram file planning")
            fixture.sessions.getValue("chat-tg-file").getJSONObject("info").put("source", "telegram")
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-tg-file"))
        },
        canonical = true,
    ) { vm, fixture ->
        compose.runOnIdle { vm.selectSession("chat-tg-file") }
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-tg-file" && vm.chat.value.projectionReady }
        val key = fixture.scope.session("chat-tg-file").key
        compose.runOnIdle {
            vm.composer(TextFieldValue("Read this file"))
            flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("id" to "file-1", "name" to "report.pdf", "mime" to "application/pdf",
                "staged_base64" to "JVBERi0xLjQ=", "scope_key" to key))
        }
        await { compose.onAllNodes(hasTestTag("message-send") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-send").performClick()
        val refused = ATTACHMENT_REFUSED_LINE.replace("{0}", "report.pdf")
        await { fixture.requests.any { it.string("method") == "file.attach" } }
        await { vm.ui.value.notice == refused && vm.chat.value.queued.any { item ->
            item.text == "Read this file" && item.attachments.any { it.string("name") == "report.pdf" }
        } }
        assertTrue("the refused file never became a prompt", fixture.requests.none { it.string("method") == "prompt.submit" })
        assertTrue("the failed send is not left in flight", vm.chat.value.uncertain.isBlank())
    }

    /** Row 484: a picture sent into a messenger chat goes through, as in Hermes; only other files are refused there. */
    @Test fun telegramChatTakesAPicture() = withFixture(
        prepare = { _, fixture ->
            fixture.addProfileConversation("default", "chat-tg-photo", "Telegram photos")
            fixture.sessions.getValue("chat-tg-photo").getJSONObject("info").put("source", "telegram")
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-tg-photo"))
        },
        canonical = true,
    ) { vm, fixture ->
        compose.runOnUiThread { vm.openConversation(fixture.snapshot("chat-tg-photo").put("profile", "default")) }
        await { vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-tg-photo" && vm.chat.value.projectionReady }
        compose.runOnIdle {
            vm.composer(TextFieldValue("Look at this"))
            flow<List<JSONObject>>(vm, "_attachments").value = listOf(json("id" to "photo-1", "name" to "photo.png", "mime" to "image/png",
                "staged_base64" to "c2FtcGxl", "scope_key" to fixture.scope.session("chat-tg-photo").key))
        }
        await { compose.onAllNodes(hasTestTag("message-send") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-send").performClick()
        await { fixture.requests.any { it.string("method") == "prompt.submit" } }
        assertTrue("the picture went as a picture", fixture.requests.any { it.string("method") == "image.attach_bytes" })
        assertTrue("no file.attach for a picture", fixture.requests.none { it.string("method") == "file.attach" })
    }

    /** Row 484 Must 1: one messenger line at the composer, absent in a Beacon chat and never blocking Send. */
    @Test fun messengerDisclosureShowsOnlyForMessengerChats() = withFixture(
        prepare = { vm, fixture ->
            fixture.addProfileConversation("default", "chat-tg-note", "Telegram planning")
            fixture.sessions.getValue("chat-tg-note").getJSONObject("info").put("source", "telegram")
            fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b", "chat-tg-note"))
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().put("source", "android"))
        },
        canonical = true,
    ) { vm, _ ->
        assertTrue("a Beacon chat shows no messenger line", compose.onAllNodesWithTag("composer-messenger-disclosure").fetchSemanticsNodes().isEmpty())
        compose.runOnIdle { vm.selectSession("chat-tg-note") }
        await { vm.chat.value.sessionId == "chat-tg-note" && vm.chat.value.projectionReady }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("composer-messenger-disclosure").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("composer-messenger-disclosure").assertTextContains("Answers can also go to Telegram.")
        compose.onNodeWithTag("message-input").performTextInput("Still writable")
        await { compose.onAllNodes(hasTestTag("message-send") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Row 484 Must 2B: session_read_only returns the words to the composer and never asks again. */
    @Test fun sessionReadOnlyRestoresTheMessageAndNeverSendsItAgain() = withFixture(
        prepare = { _, fixture -> fixture.sessionReadOnlyPromptText = "Keep this draft" },
        canonical = true,
    ) { vm, fixture ->
        // Words typed while Hermes is still answering stay in the box, after the returned ones.
        fixture.onSessionReadOnly = { compose.runOnUiThread { vm.composer(TextFieldValue("Typed meanwhile")) } }
        val box = "Keep this draft\n\nTyped meanwhile"
        compose.onNodeWithTag("message-input").performTextInput("Keep this draft")
        await { compose.onAllNodes(hasTestTag("message-send") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("message-send").performClick()
        page = { "box=\"${vm.composer.value.text}\" notice=\"${vm.ui.value.notice}\" uncertain=${vm.chat.value.uncertain} queued=${vm.chat.value.queued.size} sent=${fixture.requests.count { it.string("method") == "prompt.submit" }}" }
        await { vm.ui.value.notice == "This chat can only be read. Start a new chat." && vm.composer.value.text == box }
        assertTrue("not left uncertain", vm.chat.value.uncertain.isBlank())
        assertTrue("no queue row was added", vm.chat.value.queued.isEmpty())
        compose.onNodeWithTag("message-input").assertTextContains(box)
        Thread.sleep(500)
        compose.waitForIdle()
        assertEquals(1, fixture.requests.count { it.string("method") == "prompt.submit" && it.optJSONObject("params")?.string("text") == "Keep this draft" })
    }

    /** Row 484 Must 2B: words a background run gave back are in the box on return, with what was typed there, and stay saved. */
    @Test fun aBackgroundReadOnlyRefusalReachesTheOpenMessageBox() = withFixture { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        compose.runOnIdle { vm.foreground(true) }
        compose.onNodeWithTag("message-input").performTextInput("Typed before leaving")
        compose.runOnIdle { vm.foreground(false) }
        fun savedText() = runBlocking { app.cache.read(scope, draftKind(scope))?.let(Draft::decodeStored)?.text }
        await { savedText() == "Typed before leaving" }
        // What the background job does with a queued message Hermes refuses as read-only.
        val row = QueuedMessage("Sent from the background", id = "bg-row")
        val send = PendingSend.create(scope, Draft(row.text), row).copy(state = SEND_PREPARING)
        runBlocking {
            app.cache.changeBox(scope) { (it ?: Draft()).copy(queued = listOf(row)) }
            checkNotNull(app.cache.claimQueued(send, closed = true))
            checkNotNull(SavedOutbox(app.cache).restoreToDraft(send, send.encode()))
        }
        compose.runOnIdle { vm.foreground(true) }
        val box = "Sent from the background\n\nTyped before leaving"
        await { vm.composer.value.text == box }
        assertTrue("no waiting row is left", vm.chat.value.queued.isEmpty())
        runBlocking { vm.checkpointNow() }
        assertEquals(box, savedText())
    }

    @Test fun anOmittedBoardRowDoesNotCloseItsTaskOrLoseTheComment() {
        val built = androidx.compose.runtime.mutableStateOf(true)
        withFixture(prepare = { _, fixture -> fixture.preferredBoard = "default" }, content = { vm, _ ->
            val kept = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            if (built.value) kept.SaveableStateProvider("screen") { FoldedBoard { KanbanScreen(vm) } }
        }) { vm, fixture ->
            await { compose.onAllNodesWithTag("kanban-edit:t_fixture").fetchSemanticsNodes().isNotEmpty() }
            openTaskDetail(fixture, "t_fixture")
            val comment = compose.onNodeWithTag("kanban-comment-input")
            await { compose.onAllNodesWithTag("kanban-comment-input").fetchSemanticsNodes().isNotEmpty() }
            comment.performScrollTo().performTextInput("Still writing")
            compose.runOnIdle { built.value = false }
            compose.runOnIdle {
                // Leave the task endpoint intact but omit the card from both listing sources.
                fixture.boardTasks.getValue("t_fixture").put("_board", "work")
                vm.storeData(kanbanBoardKey("default"), json("columns" to JSONArray()))
                built.value = true
            }
            await { compose.onAllNodesWithTag("kanban-comment-input").fetchSemanticsNodes().isNotEmpty() }
            comment.assertTextContains("Still writing")
        }
    }

    @Test fun aRefusedCommentIsSaidWhereHeStands() = withFixture(
        prepare = { _, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_long"] = json("id" to "t_long", "title" to "A long task", "body" to (1..60).joinToString("\n") { "Synthetic line $it" },
                "status" to "ready", "assignee" to "default", "priority" to 1)
        },
        content = { vm, _ -> FoldedBoard { KanbanScreen(vm) } },
    ) { _, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_long").fetchSemanticsNodes().isNotEmpty() }
        openTaskDetail(fixture, "t_long")
        await { compose.onAllNodesWithTag("kanban-comment-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-comment-input").performScrollTo().performTextInput("Synthetic comment")
        fixture.refuseNextTaskComment = true
        compose.onNodeWithTag("kanban-comment-send").performScrollTo().performClick()
        await { compose.onAllNodesWithTag("kanban-detail-notice").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-detail-notice").assertIsDisplayed()
        compose.onNodeWithTag("kanban-comment-input").assertIsDisplayed().assertTextContains("Synthetic comment")
    }

    /** Audit 188: Hermes had the comment, its answer was lost, and the same words stood ready to go a second time. */
    @Test fun aCommentWhoseAnswerWasLostLeavesTheBox() = withFixture(
        prepare = { _, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_lost"] = json("id" to "t_lost", "title" to "Order the chairs", "status" to "ready", "assignee" to "default", "priority" to 1)
        },
        content = { vm, _ -> FoldedBoard { KanbanScreen(vm) } },
    ) { _, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_lost").fetchSemanticsNodes().isNotEmpty() }
        openTaskDetail(fixture, "t_lost")
        await { compose.onAllNodesWithTag("kanban-comment-input").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-comment-input").performScrollTo().performTextInput("Twelve are enough")
        fixture.loseNextTaskCommentAnswer = true
        compose.onNodeWithTag("kanban-comment-send").performScrollTo().performClick()
        await { compose.onAllNodes(hasText("Twelve are enough") and !androidx.compose.ui.test.hasSetTextAction()).fetchSemanticsNodes().size == 1 }
        compose.waitForIdle()
        compose.onAllNodes(hasText("Twelve are enough") and androidx.compose.ui.test.hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithTag("kanban-comment-send").assertIsNotEnabled()
        compose.onNodeWithTag("kanban-detail-notice").assertDoesNotExist()
    }

    /** Audit 191: a fold in the middle of a comment gave Comment back before Hermes had the words, and one more tap sent them twice. */
    @Test fun aCommentCutByAFoldWaitsForHermes() {
        val page = androidx.compose.runtime.mutableStateOf<androidx.compose.runtime.saveable.SaveableStateRegistry?>(androidx.compose.runtime.saveable.SaveableStateRegistry(null) { true })
        withFixture(
            prepare = { _, fixture ->
                fixture.boardTasks.clear()
                fixture.boardTasks["t_fold"] = json("id" to "t_fold", "title" to "Order the chairs", "status" to "ready", "assignee" to "default", "priority" to 1)
            },
            content = { vm, _ -> page.value?.let { kept -> androidx.compose.runtime.CompositionLocalProvider(androidx.compose.runtime.saveable.LocalSaveableStateRegistry provides kept) { FoldedBoard { KanbanScreen(vm) } } } },
        ) { _, fixture ->
            await { compose.onAllNodesWithTag("kanban-edit:t_fold").fetchSemanticsNodes().isNotEmpty() }
            openTaskDetail(fixture, "t_fold")
            await { compose.onAllNodesWithTag("kanban-comment-input").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("kanban-comment-input").performScrollTo().performTextInput("Twelve are enough")
            val got = java.util.concurrent.CountDownLatch(1); val lands = java.util.concurrent.CountDownLatch(1)
            val drawn = java.util.concurrent.CountDownLatch(1); val looks = java.util.concurrent.atomic.AtomicInteger()
            fun java.util.concurrent.CountDownLatch.held() = await(20, java.util.concurrent.TimeUnit.SECONDS)
            fixture.beforeTaskComment = { got.countDown(); lands.held() }
            try {
                compose.onNodeWithTag("kanban-comment-send").performScrollTo().performClick()
                assertTrue(got.held())
                // The first look of the folded page comes before the words are saved, the second one after.
                fixture.beforeTaskDetail = { if (looks.incrementAndGet() > 1) { drawn.held(); lands.countDown(); repeat(400) { if (fixture.taskComments["t_fold"].isNullOrEmpty()) Thread.sleep(25) } } }
                val saved = compose.runOnIdle { page.value!!.performSave() }
                compose.runOnIdle { page.value = null }
                compose.waitForIdle()
                compose.runOnIdle { page.value = androidx.compose.runtime.saveable.SaveableStateRegistry(saved) { true } }
                await { compose.onAllNodesWithTag("kanban-comment-input").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("kanban-comment-input").assertTextContains("Twelve are enough")
                compose.onNodeWithTag("kanban-comment-send").assertIsNotEnabled()
                drawn.countDown()
                await { fixture.taskComments["t_fold"].orEmpty().size == 1 }
                // Once on the page as the comment, and no longer in the box.
                await { compose.onAllNodes(hasText("Twelve are enough") and hasTestTag("kanban-comment-input")).fetchSemanticsNodes().isEmpty() &&
                    compose.onAllNodesWithText("Twelve are enough").fetchSemanticsNodes().size == 1 }
                compose.onNodeWithTag("kanban-comment-input").assertIsEnabled()
            } finally { lands.countDown(); drawn.countDown() }
        }
    }

    @Test fun kanbanTaskDetailShowsLogFollowsCommentsAndStopsARun() = withFixture(
        prepare = { _, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_detail"] = json("id" to "t_detail", "title" to "Check the worker log", "body" to "Watch the run",
                "status" to "running", "assignee" to "default", "priority" to 1, "latest_summary" to "Still working")
            fixture.taskLogs["t_detail"] = "worker line one"
            fixture.taskRuns["t_detail"] = CopyOnWriteArrayList(listOf(json("id" to 42, "task_id" to "t_detail", "profile" to "default",
                "status" to "running", "started_at" to 1_700_000_200, "ended_at" to JSONObject.NULL, "outcome" to JSONObject.NULL,
                "summary" to JSONObject.NULL, "error" to JSONObject.NULL)))
        },
        content = { vm, _ -> FoldedBoard { KanbanScreen(vm) } },
    ) { _, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_detail").fetchSemanticsNodes().isNotEmpty() }
        openTaskDetail(fixture, "t_detail")
        await { compose.onAllNodesWithTag("kanban-log-content").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-log-content", useUnmergedTree = true).assertTextContains("worker line one")
        compose.onNode(hasTestTag("kanban-detail-status") and hasAnyDescendant(hasText("Running")), useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("kanban-stop-run").assertExists()
        // 324: the run section marks the live run with a dot, not the word.
        compose.onNode(hasTestTag("status-dot") and androidx.compose.ui.test.hasContentDescription("Running") and hasAnyAncestor(hasTestTag("kanban-active-run")), useUnmergedTree = true).assertExists()

        fun logReads() = fixture.requests.count { it.string("path") == "/api/plugins/kanban/tasks/t_detail/log" }
        fun boardReads() = fixture.requests.count { it.string("path") == "/api/plugins/kanban/board" }

        // Follow uses a smaller log tail and never reloads or reorders the board behind the dialog.
        val boardBeforeFollow = boardReads()
        compose.onNodeWithTag("kanban-follow").performClick()
        await { compose.onAllNodesWithText("Following").fetchSemanticsNodes().isNotEmpty() }
        fixture.taskLogs["t_detail"] = "worker line one\nworker line two"
        await { compose.onAllNodes(hasTestTag("kanban-log-content") and hasText("worker line two", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        val followLog = fixture.requests.last { it.string("path") == "/api/plugins/kanban/tasks/t_detail/log" }
        assertTrue("Follow reads the smaller tail", followLog.getString("query").contains("tail=$KANBAN_FOLLOW_LOG_TAIL_BYTES"))
        assertEquals("Following the detail does not reload the board", boardBeforeFollow, boardReads())

        // Ending the run stops Follow by itself and stops further polling.
        compose.runOnIdle { fixture.taskRuns.getValue("t_detail").single().put("ended_at", System.currentTimeMillis() / 1000).put("status", "ended") }
        await { compose.onAllNodes(hasTestTag("kanban-follow") and hasText("Follow")).fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodesWithTag("kanban-stop-run").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("kanban-follow").assertIsNotEnabled()
        Thread.sleep(500)
        val stopped = logReads()
        Thread.sleep(KANBAN_FOLLOW_POLL_MS + 600)
        compose.waitForIdle()
        assertEquals("Follow stops itself when the run ends", stopped, logReads())

        // Comment posts to Hermes and comes back in the detail.
        compose.onNodeWithTag("kanban-comment-input").performScrollTo().performTextInput("Please check the logs")
        compose.onNodeWithTag("kanban-comment-send").performScrollTo().performClick()
        await { fixture.taskComments["t_detail"]?.any { it.string("body") == "Please check the logs" } == true }
        await { compose.onAllNodes(hasText("Please check the logs") and hasAnyAncestor(hasTestTag("kanban-comments")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

        // A fresh active run can still be stopped; the control disappears only after the reload.
        compose.runOnIdle {
            fixture.taskRuns["t_detail"] = CopyOnWriteArrayList(listOf(json("id" to 43, "task_id" to "t_detail", "profile" to "default",
                "status" to "running", "started_at" to 1_700_000_300, "ended_at" to JSONObject.NULL)))
        }
        compose.onNodeWithTag("kanban-detail-refresh").performClick()
        await { compose.onAllNodesWithTag("kanban-stop-run").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-stop-run").performScrollTo().performClick()
        await { fixture.taskRuns.getValue("t_detail").single().let { it.has("ended_at") && !it.isNull("ended_at") } }
        await { compose.onAllNodesWithTag("kanban-stop-run").fetchSemanticsNodes().isEmpty() }
        val terminate = fixture.requests.last { it.string("method") == "POST" && it.string("path").endsWith("/runs/43/terminate") }
        assertEquals("{}", terminate.getJSONObject("body").toString())
        assertTrue(terminate.getString("query").contains("board=default"))
        Thread.sleep(500)
        val boardBeforeClose = boardReads()
        compose.onNodeWithTag("kanban-detail-close").performClick()
        await { compose.onAllNodesWithTag("kanban-detail").fetchSemanticsNodes().isEmpty() }
        await { boardReads() > boardBeforeClose }
    }

    @Test fun kanbanTriageActionsShowHermesRefusalInlineAndMoveTheTask() = withFixture(
        prepare = { _, fixture ->
            fixture.boardTasks.clear()
            fixture.boardTasks["t_triage"] = json("id" to "t_triage", "title" to "Draft the packing list", "body" to "Not planned yet",
                "status" to "triage", "assignee" to "", "priority" to 0)
        },
        content = { vm, _ -> KanbanScreen(vm) },
    ) { _, fixture ->
        await { compose.onAllNodesWithTag("kanban-edit:t_triage").fetchSemanticsNodes().isNotEmpty() }
        openTaskDetail(fixture, "t_triage")
        await { compose.onAllNodesWithTag("kanban-specify").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-decompose").assertExists()

        fixture.specifyRefusal = "Not enough detail"
        compose.onNodeWithTag("kanban-specify").performClick()
        await { compose.onAllNodes(hasText("Not enough detail") and hasAnyAncestor(hasTestTag("kanban-detail"))).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-decompose").performClick()
        await { fixture.requests.any { it.string("method") == "POST" && it.string("path") == "/api/plugins/kanban/tasks/t_triage/decompose" } }

        fixture.specifyRefusal = null
        compose.onNodeWithTag("kanban-specify").performClick()
        await { fixture.boardTasks.getValue("t_triage").string("status") == "todo" }
        await { compose.onAllNodesWithTag("kanban-specify").fetchSemanticsNodes().isEmpty() }
        await { compose.onAllNodes(hasTestTag("kanban-detail-status") and hasAnyDescendant(hasText("To do")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    private fun muteWords() = compose.onNodeWithTag("conversation-mute").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].joinToString { it.text }

    /** Row 116: the chat's menu opens, and its Mute row opens the page of [choice]. */
    private fun openMutePage(choice: String) {
        compose.onNodeWithContentDescription("Chat actions").performClick()
        await { shown("conversation-mute") }
        compose.onNodeWithTag("conversation-mute").performScrollTo().performClick()
        await { shown(choice) }
    }

    @Test fun chatMenuMutesAlertsThroughThePluginAndShowsTheActiveMute() = withFixture { vm, fixture ->
        await { compose.onAllNodesWithContentDescription("Chat actions").fetchSemanticsNodes().isNotEmpty() }
        openMutePage("conversation-mute-1h")
        compose.onNodeWithTag("conversation-mute-8h").assertExists()
        compose.onNodeWithTag("conversation-mute-until_on").assertExists()

        // Refused: the menu is gone at the tap, so the app's own line says it, and nothing is taken as muted.
        fixture.muteFailure = true
        compose.onNodeWithTag("conversation-mute-1h").performClick()
        await { !shown("conversation-mute-menu") }
        await { vm.ui.value.notice == "Couldn't change the chat's alerts. Try again." }
        assertFalse(fixture.chatMutes.containsKey("chat-a"))
        fixture.muteFailure = false
        compose.runOnIdle { vm.notice("") }

        fixture.holdNextMuteWrite = true
        openMutePage("conversation-mute-1h")
        compose.onNodeWithTag("conversation-mute-1h").performClick()
        await { fixture.muteWriteCaptured.count == 0L }
        assertFalse("the menu closes at the tap, before Hermes answers", shown("conversation-mute-1h"))
        fixture.releaseMuteWrite.countDown()
        await { fixture.chatMutes.containsKey("chat-a") }
        val put = fixture.requests.last { it.string("method") == "PUT" && it.string("path") == "/api/plugins/beacon/mobile/chats/mute" }
        val body = put.getJSONObject("body")
        assertEquals("default", body.getString("profile"))
        assertEquals("chat-a", body.getString("conversation_id"))
        assertEquals("1h", body.getString("duration"))
        await { vm.data.value["chat-mutes"]?.rows("mutes")?.any { it.string("conversation_id") == "chat-a" } == true }

        openMutePage("conversation-mute-off")
        compose.onNodeWithTag("conversation-mute-1h").assertDoesNotExist()
        compose.onNodeWithTag("conversation-mute-off").performClick()
        await { !fixture.chatMutes.containsKey("chat-a") }
        await { fixture.requests.count { it.string("method") == "PUT" && it.string("path") == "/api/plugins/beacon/mobile/chats/mute" } == 3 }
        val off = fixture.requests.last { it.string("method") == "PUT" && it.string("path") == "/api/plugins/beacon/mobile/chats/mute" }
        assertEquals("off", off.getJSONObject("body").getString("duration"))
        await { vm.data.value["chat-mutes"]?.rows("mutes")?.isEmpty() == true }
        openMutePage("conversation-mute-1h")
    }

    /** 225: a real missing route offers the plugin's update at the tap; the row stands as ever. */
    @Test fun chatMenuOffersThePluginUpdateWithoutThePluginRoute() = withFixture { vm, fixture ->
        fixture.muteReadMissing = true
        await { compose.onAllNodesWithContentDescription("Chat actions").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        await { vm.data.value["chat-mutes"]?.has("_error") == true }
        compose.onNodeWithTag("plugin-behind-update").assertDoesNotExist()
        compose.onNodeWithTag("conversation-mute").performScrollTo().performClick()
        await { shown("plugin-behind-update") }
        compose.onAllNodesWithTag("conversation-mute-1h").assertCountEquals(0)
        pictures("plugin-behind-chat-menu")
        compose.onNodeWithTag("plugin-behind-update").performClick()
        await { vm.ui.value.tab == "More" && vm.ui.value.morePage == "App updates" }
    }

    /** The owner's rule: what Hermes answers changes words in a row; no row of the open menu comes, goes or moves, and its card keeps its size. */
    private fun theMenuStandsStill(vm: BeaconViewModel, fixture: NativeExperienceFixture, words: String) {
        await { compose.onAllNodesWithContentDescription("Chat actions").fetchSemanticsNodes().isNotEmpty() }
        await { vm.data.value["project-of:chat-a"]?.has("project") == true }
        // As on a phone that knows nothing of this chat yet.
        compose.runOnIdle {
            vm.screens.invalidate(fixture.scope, "/api/projects/for-session"); vm.storeData("project-of:chat-a", JSONObject())
            vm.screens.invalidate(fixture.scope, "/api/plugins/beacon/mobile/chats/mute"); vm.storeData("chat-mutes", JSONObject())
        }
        fixture.holdNextMuteRead = true; fixture.holdNextProjectRead = true
        compose.onNodeWithContentDescription("Chat actions").performClick()
        await { shown("conversation-mute") && fixture.muteReadCaptured.count == 0L && fixture.projectReadHeld.count == 0L }
        compose.waitForIdle()
        val first = places("conversation-actions-menu")
        assertEquals("Mute alerts", muteWords())
        fixture.releaseMuteRead.countDown(); fixture.releaseCreateAcknowledgement()
        await { vm.data.value["chat-mutes"]?.let { it.has("mutes") || it.has("_error") } == true && vm.data.value["project-of:chat-a"]?.has("project") == true }
        await { muteWords().startsWith(words) }
        compose.waitForIdle()
        assertEquals("rows and card after Hermes answered", first, places("conversation-actions-menu"))
    }

    /** Every row of an open menu, and its card. */
    private fun places(menu: String) = compose.onAllNodes(hasClickAction() and hasAnyAncestor(hasTestTag(menu))).fetchSemanticsNodes().map { it.boundsInRoot } +
        compose.onNodeWithTag(menu).fetchSemanticsNode().boundsInRoot

    @Test fun historysMenuStandsStillWhenHermesNamesNoProject() = withFixture { vm, fixture ->
        fixture.sessions.getValue("chat-b").getJSONObject("info").put("cwd", "C:/synthetic-elsewhere")
        compose.runOnIdle { vm.toggleSessions(true) }
        await { vm.ui.value.sessions.any { sessionRowId(it) == "chat-b" } }
        compose.runOnIdle { vm.screens.invalidate(fixture.scope, "/api/projects/for-session"); vm.storeData("project-of:chat-b", JSONObject()) }
        fixture.holdNextProjectRead = true
        compose.onNodeWithTag("history-row:chat-b").performScrollTo().performTouchInput { longClick() }
        await { shown("history-row-menu") && fixture.projectReadHeld.count == 0L }
        compose.waitForIdle()
        val first = places("history-row-menu")
        fixture.releaseCreateAcknowledgement()
        await { vm.data.value["project-of:chat-b"]?.has("project") == true }
        await { compose.onAllNodesWithText("Add to project…").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        assertEquals("rows and card after Hermes answered", first, places("history-row-menu"))
    }

    /** The waiting message goes out while the menu is open: its row stays, so Delete does not come up under the finger. */
    @Test fun theChatMenuStandsStillWhenTheWaitingMessageGoesOut() = withFixture { vm, _ ->
        await { compose.onAllNodesWithContentDescription("Chat actions").fetchSemanticsNodes().isNotEmpty() }
        await { vm.data.value["project-of:chat-a"]?.has("project") == true }
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(QueuedMessage("Waits"))) }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        await { compose.onAllNodesWithText("Message queue").fetchSemanticsNodes().isNotEmpty() && vm.data.value["chat-mutes"]?.has("mutes") == true }
        compose.waitForIdle()
        val first = places("conversation-actions-menu")
        compose.runOnIdle { flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = emptyList()) }
        compose.waitForIdle()
        assertEquals("rows and card after the message went out", first, places("conversation-actions-menu"))
    }

    /** The sheet opened before Hermes has said the chat's project: the list comes together with Open and Remove, never before them. */
    @Test fun theProjectSheetShowsNoListBeforeHermesNamedTheProject() = withFixture { vm, fixture ->
        await { compose.onAllNodesWithContentDescription("Chat actions").fetchSemanticsNodes().isNotEmpty() }
        await { vm.data.value["project-of:chat-a"]?.has("project") == true }
        compose.runOnIdle { vm.screens.invalidate(fixture.scope, "/api/projects/for-session"); vm.storeData("project-of:chat-a", JSONObject()); vm.loadNativeProjects() }
        await { vm.data.value["native-projects"]?.has("projects") == true }
        fixture.holdNextProjectRead = true
        compose.onNodeWithContentDescription("Chat actions").performClick()
        await { shown("conversation-project") && fixture.projectReadHeld.count == 0L }
        compose.onNodeWithTag("conversation-project").performScrollTo().performClick()
        await { compose.onAllNodesWithText("Manage projects").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        compose.onNodeWithText("New project").assertDoesNotExist()
        fixture.releaseCreateAcknowledgement()
        await { shown("conversation-project-remove") }
        compose.onNodeWithText("New project").assertExists()
    }

    /** The phone keeps no private chat in its saved mutes, so opening the menu again must not paint that list over the full one. */
    @Test fun aMutedPrivateChatSaysItAgainAtTheNextOpening() = withFixture { vm, fixture ->
        runBlocking { app.privateChats.mark(fixture.scope.session("chat-a")) }
        fixture.chatMutes["chat-a"] = json("conversation_id" to "chat-a", "expires_at" to JSONObject.NULL)
        await { compose.onAllNodesWithContentDescription("Chat actions").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        await { shown("conversation-mute") && muteWords() == "Alerts are muted" }
        Espresso.pressBack()
        await { !shown("conversation-mute") }
        fixture.holdNextMuteRead = true
        compose.runOnIdle { vm.load("chat-mutes", "/api/plugins/beacon/mobile/chats/mute", force = true, quiet = true) }
        await { fixture.muteReadCaptured.count == 0L }
        compose.onNodeWithContentDescription("Chat actions").performClick()
        await { shown("conversation-mute") }
        assertEquals("Alerts are muted", muteWords())
        fixture.releaseMuteRead.countDown()
    }

    /** Without Beacon's plugin the three durations could never work: the page offers the plugin instead. */
    @Test fun theMutePageOffersNoDurationsWithoutThePlugin() = withFixture { vm, fixture ->
        await { compose.onAllNodesWithContentDescription("Chat actions").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { vm.storeData("chat-mutes", json("_error" to "Not found", "_status" to 404)) }
        fixture.holdNextMuteRead = true
        compose.onNodeWithContentDescription("Chat actions").performClick()
        compose.onNodeWithTag("conversation-mute").performScrollTo().performClick()
        await { shown("plugin-behind-update") }
        compose.onAllNodesWithTag("conversation-mute-1h").assertCountEquals(0)
        fixture.releaseMuteRead.countDown()
    }

    @Test fun theChatMenuStandsStillWhenTheChatIsNotMuted() = withFixture { vm, fixture -> theMenuStandsStill(vm, fixture, "Mute alerts") }

    @Test fun theChatMenuStandsStillWhenTheChatIsMutedForAWhile() = withFixture { vm, fixture ->
        fixture.chatMutes["chat-a"] = json("conversation_id" to "chat-a", "expires_at" to System.currentTimeMillis() / 1000 + 3600)
        theMenuStandsStill(vm, fixture, "Muted until")
    }

    @Test fun theChatMenuStandsStillWhenTheChatIsMutedWithoutAnEnd() = withFixture { vm, fixture ->
        fixture.chatMutes["chat-a"] = json("conversation_id" to "chat-a", "expires_at" to JSONObject.NULL)
        theMenuStandsStill(vm, fixture, "Alerts are muted")
    }

    @Test fun theChatMenuStandsStillWhenThePluginIsBehind() = withFixture { vm, fixture ->
        fixture.muteReadMissing = true
        theMenuStandsStill(vm, fixture, "Mute alerts")
    }

    /** 184 dp is what the menu leaves a row's words, between its icon and its arrow. The longest translations, at twice the text size. */
    @Test fun theEndOfAMuteStandsWholeAtLargeText() {
        val words = androidx.compose.runtime.mutableStateOf("Muted until {0}")
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 2f)) {
                BeaconTheme { Box(Modifier.width(184.dp).testTag("words")) { dev.hermes.android.ui.MuteWords(words.value, "10:00 PM") } }
            }
        }
        for (one in listOf("Muted until {0}", "Stummgeschaltet bis {0}", "En sourdine jusqu'au {0}", "{0} tarihine kadar sessizde", "\u062a\u0645 \u0643\u062a\u0645 \u0627\u0644\u0635\u0648\u062a \u062d\u062a\u0649 {0}")) {
            compose.runOnIdle { words.value = one }
            compose.waitForIdle()
            val laid = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            val time = compose.onNodeWithText("10:00 PM")
            time.performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(laid) }
            // hasVisualOverflow is also true for a one-line text narrower than its column.
            assertTrue("the time is cut in: $one", laid.single().run { multiParagraph.maxIntrinsicWidth <= size.width + 0.5f })
            val room = compose.onNodeWithTag("words").fetchSemanticsNode().boundsInRoot
            val at = time.fetchSemanticsNode().boundsInRoot
            assertTrue("the time leaves the row in: $one", at.left >= room.left && at.right <= room.right)
        }
    }

    @Test fun aRefusedMuteIsSaidInAnotherProfileToo() = withFixture(prepare = { vm, fixture -> vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) } }) { vm, fixture ->
        await { compose.onAllNodesWithContentDescription("Chat actions").fetchSemanticsNodes().isNotEmpty() }
        openMutePage("conversation-mute-1h")
        fixture.muteFailure = true
        fixture.holdNextMuteWrite = true
        compose.onNodeWithTag("conversation-mute-1h").performClick()
        await { fixture.muteWriteCaptured.count == 0L }
        compose.runOnIdle { vm.switchProfile("coder") }
        await { vm.client?.scope?.profile == "coder" && vm.chat.value.projectionReady }
        fixture.releaseMuteWrite.countDown()
        await { vm.ui.value.notice == "Couldn't change the chat's alerts. Try again." }
        assertEquals("coder", vm.ui.value.profile)
    }

    @Test fun largePhotoThumbnailStoresFewerThanOneHundredKilobytes() {
        val source = Bitmap.createBitmap(4000, 3000, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(source)
        val paint = Paint()
        for (y in 0 until 3000 step 60) {
            paint.color = Color.rgb(20 + (y / 60) % 200, 40 + (y / 90) % 150, 120 + (y / 40) % 100)
            canvas.drawRect(0f, y.toFloat(), 4000f, (y + 60).toFloat(), paint)
        }
        for (i in 0 until 30) {
            paint.color = Color.rgb(200, 180 - i * 4, 40 + i * 5)
            canvas.drawCircle((i * 137 % 4000).toFloat(), (i * 211 % 3000).toFloat(), 180f, paint)
        }
        val sample = thumbnailSampleSize(4000, 3000, 288)
        assertEquals(8, sample)
        val small = Bitmap.createScaledBitmap(source, 4000 / sample, 3000 / sample, true)
        source.recycle()
        val stored = thumbnailStorageBytes(small)
        assertTrue("expected compressed bytes, got ${stored.size}", stored.isNotEmpty())
        assertTrue("stored thumbnail is ${stored.size} bytes", stored.size < 100 * 1024)
        val decoded = BitmapFactory.decodeByteArray(stored, 0, stored.size)
        assertNotNull(decoded)
        assertEquals(500, decoded.width)
        assertEquals(375, decoded.height)
        decoded.recycle()
        small.recycle()
    }
}
