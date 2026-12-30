package dev.hermes.android

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.text.input.TextFieldValue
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
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.BotModeBot
import dev.hermes.android.data.ChatAttachmentStore
import dev.hermes.android.data.NativeBotModeController
import dev.hermes.android.data.NativeBotModeState
import dev.hermes.android.data.changeBox
import dev.hermes.android.data.NativeInboxItem
import dev.hermes.android.data.NativeInboxPage
import dev.hermes.android.tasks.SCHEDULE_EFFORT_FIELD
import dev.hermes.android.tasks.SCHEDULE_MODEL_FIELD
import dev.hermes.android.tasks.ScheduleFormat
import dev.hermes.android.tasks.scheduleModelValue
import dev.hermes.android.ui.FileThumbnail
import dev.hermes.android.ui.INBOX_DATA_KEY
import dev.hermes.android.ui.InboxSection
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.NativeWindowLayout
import dev.hermes.android.ui.ScheduleEffortWords
import dev.hermes.android.ui.ScheduleModelWords
import dev.hermes.android.ui.SidebarNavigation
import dev.hermes.android.ui.cronForm
import dev.hermes.android.ui.inboxJson
import dev.hermes.android.ui.inboxRuns
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference

/** Rows 112, 114, 234 and 456 UI: real UI controls over synthetic in-process data only. */
class Batch4ListsUiTest {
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
        block: (BeaconViewModel, NativeExperienceFixture) -> Unit,
    ) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        // Each case gets its own owner so saved drafts and shells from one case never leak into the next.
        val fixture = NativeExperienceFixture("synthetic-owner-${System.nanoTime()}")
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
            compose.setContent {
                val density = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(density.density, 1f)) {
                    NativeLocalization("en") { BeaconTheme {
                        NativeWindowLayout(compose.activity) { Box(Modifier.fillMaxSize()) { content(vm, fixture) } }
                    } }
                }
            }
            compose.waitForIdle()
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking { app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior } }
        }
    }

    private fun await(condition: () -> Boolean) = compose.waitUntil(20_000, condition)

    /** 225: the line for a route the installed plugin lacks carries the way to the update page. */
    @Test fun aPluginThatLacksARouteOffersItsUpdate() = withFixture { vm, _ ->
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(error = "Update the Beacon plugin for this.") }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Update").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Update").performClick()
        compose.waitUntil(10_000) { vm.ui.value.tab == "More" && vm.ui.value.morePage == "App updates" }
        assertEquals("", vm.ui.value.error)
    }

    /** 217: a line that names a refresh carries the button, which reads the open page again and sends nothing. */
    @Test fun aChangedChatLineOffersRefreshWhichReadsThePageAgain() = withFixture { vm, fixture ->
        compose.runOnIdle { vm.tab("Projects") }
        fun reads() = fixture.requests.count { it.string("method") == "projects.list" }
        compose.waitUntil(15_000) { reads() > 0 }
        compose.waitForIdle()
        val before = reads()
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(error = "This chat changed. Refresh and try again.") }
        val refresh = hasText("Refresh") and hasAnyAncestor(hasTestTag("native-feedback"))
        compose.waitUntil(10_000) { compose.onAllNodes(refresh).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(refresh).performClick()
        compose.waitUntil(15_000) { reads() > before }
        assertEquals("", vm.ui.value.error)
        assertEquals(0, fixture.requests.count { it.string("method") == "prompt.submit" })
    }

    /** 217: Refresh re-reads the open chat and leaves a waiting message waiting. */
    @Test fun refreshLeavesAWaitingMessageInTheBox() = withFixture(prepare = { vm, fixture ->
        fixture.canonicalAuthority = true
        // The chat's own 5 s watch also sends a waiting row; held back here, so only the reopen itself could.
        field(vm, "streamWatchMs", 600_000L)
    }) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        fun submits() = fixture.requests.count { it.string("method") == "prompt.submit" }
        fun reads() = fixture.requests.count { it.string("method") == "GET" && it.string("path").endsWith("/api/sessions/chat-a") }
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { reads() > 0 && vm.chat.value.projectionReady }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        val row = QueuedMessage("Synthetic waiting words")
        try {
            runBlocking { app.cache.changeBox(scope) { saved -> (saved ?: Draft()).copy(queued = listOf(row)) } }
            compose.runOnIdle {
                flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(queued = listOf(row))
                flow<AppState>(vm, "_ui").value = vm.ui.value.copy(error = "Hermes is busy. Wait a moment and try again.")
            }
            val before = reads()
            val refresh = hasText("Refresh") and hasAnyAncestor(hasTestTag("native-feedback"))
            await { compose.onAllNodes(refresh).fetchSemanticsNodes().isNotEmpty() }
            compose.onNode(refresh).performClick()
            await { reads() > before }
            runBlocking(Dispatchers.Main) { vm.awaitSelection() }
            Thread.sleep(3_000); compose.waitForIdle()
            assertEquals("Refresh sends nothing", 0, submits())
            assertEquals("the message still waits", listOf("queued"), vm.chat.value.queued.filter { it.id == row.id }.map { it.state })
            // The same state does send when the chat is simply opened again, so the check above can fail.
            compose.runOnIdle { vm.selectSession("chat-a", reopen = true) }
            await { submits() == 1 }
        } finally { runBlocking { app.cache.delete(scope, "draft") } }
    }

    /** 217: Refresh reads the same chat again, so a file still being read and the line of one that failed stay. */
    @Test fun refreshKeepsAFileStillBeingPreparedAndAFailedOne() = withFixture(prepare = { vm, fixture ->
        fixture.canonicalAuthority = true
        field(vm, "streamWatchMs", 600_000L)
    }) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        fun reads() = fixture.requests.count { it.string("method") == "GET" && it.string("path").endsWith("/api/sessions/chat-a") }
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { reads() > 0 && vm.chat.value.projectionReady }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        val file = java.io.File.createTempFile("refresh-upload-", ".txt", java.io.File(app.cacheDir, "exports").apply { mkdirs() })
            .apply { writeText("Synthetic notes picked before the refresh") }
        val held = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()
        fun statuses() = vm.attachmentPreparation.value.map { it.string("status") }.sorted()
        try {
            compose.runOnIdle { vm.upload(android.net.Uri.parse("content://missing-fixture/not-found")) }
            await { statuses() == listOf("error") }
            vm.attachmentReadGateForTest = { held.complete(Unit); release.await() }
            compose.runOnIdle { vm.upload(androidx.core.content.FileProvider.getUriForFile(app, app.packageName + ".files", file)) }
            await { held.isCompleted }
            val before = reads()
            compose.runOnIdle { vm.refreshOpenPage() }
            await { reads() > before }
            runBlocking(Dispatchers.Main) { vm.awaitSelection() }
            compose.waitForIdle()
            assertEquals("both lines stay through Refresh", listOf("error", "preparing"), statuses())
            assertEquals("the chat did not change, so nothing says it did", "", vm.ui.value.notice)
            release.complete(Unit)
            await { vm.attachments.value.size == 1 }
        } finally {
            release.complete(Unit)
            vm.attachmentReadGateForTest = null
            file.delete()
            runBlocking { app.cache.delete(scope, "draft") }
        }
    }

    /** 217: a bot's chat stands on More > Bots; Refresh reads it again there too. */
    @Test fun refreshReadsABotsChatAgain() = withFixture(prepare = { vm, fixture ->
        fixture.canonicalAuthority = true
        field(vm, "streamWatchMs", 600_000L)
    }) { vm, fixture ->
        fun reads() = fixture.requests.count { it.string("method") == "GET" && it.string("path").endsWith("/api/sessions/chat-a") }
        compose.runOnIdle { vm.selectSession("chat-a") }
        await { reads() > 0 && vm.chat.value.projectionReady }
        runBlocking(Dispatchers.Main) { vm.awaitSelection() }
        compose.runOnIdle {
            val bots = NativeBotModeController::class.java.getDeclaredField("mutable").apply { isAccessible = true }.get(vm.botMode) as MutableStateFlow<NativeBotModeState>
            bots.value = bots.value.copy(activeBot = BotModeBot("default", "Synthetic bot", ""), sessionId = "chat-a")
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "More", morePage = "Bots", botModeEnabled = true)
        }
        compose.waitForIdle()
        val before = reads()
        compose.runOnIdle {
            val selection = vm.reasoningSelection
            vm.refreshOpenPage()
            assertTrue("the bot's chat is opened again", vm.reasoningSelection > selection)
        }
        await { reads() > before }
    }

    /** 217: the reads Refresh asks again hold a connection, so an earlier page's are dropped and all of them go with the account. */
    @Test fun storedReadsAreDroppedWithTheirPageAndTheAccount() = withFixture { vm, _ ->
        fun stored() = (BeaconViewModel::class.java.getDeclaredField("pageReads").apply { isAccessible = true }.get(vm) as Map<*, *>).keys.toList()
        compose.runOnIdle { vm.load("synthetic-earlier", "/api/profiles", quiet = true) }
        compose.runOnIdle {
            vm.tab("Projects")
            vm.load("synthetic-open", "/api/profiles", quiet = true)
            assertFalse("the earlier page's read is dropped", "synthetic-earlier" in stored())
            assertTrue("synthetic-open" in stored())
            BeaconViewModel::class.java.getDeclaredMethod("forgetAppLog").apply { isAccessible = true }.invoke(vm)
            assertTrue("nothing of the account stays", stored().isEmpty())
        }
    }

    /** 217: a message Hermes turns away before it gets in carries Retry, which sends that one message once. */
    @Test fun aBusyHermesOffersRetryWhichSendsTheRefusedMessage() = withFixture(prepare = { vm, fixture ->
        fixture.gatewayBusy = true
        field(vm, "streamWatchMs", 600_000L)
    }) { vm, fixture ->
        val scope = fixture.scope.session("chat-a")
        fun submits() = fixture.requests.count { it.string("method") == "prompt.submit" }
        val retry = hasText("Retry") and hasAnyAncestor(hasTestTag("native-feedback"))
        try {
            compose.runOnIdle { vm.composer(TextFieldValue("Synthetic refused words")); vm.send() }
            await { compose.onAllNodes(retry).fetchSemanticsNodes().isNotEmpty() }
            assertEquals("Hermes is busy. Wait a moment and try again.", vm.ui.value.notice)
            assertEquals("nothing reached Hermes", 0, submits())
            fixture.gatewayBusy = false
            compose.onNode(retry).performClick()
            await { submits() == 1 }
            Thread.sleep(3_000); compose.waitForIdle()
            assertEquals("the message goes once", 1, submits())
        } finally { runBlocking { app.cache.delete(scope, "draft") } }
    }

    /** 217: a change Hermes turns away the same way (Delete, a project folder) carries Retry, which makes that one change. */
    @Test fun aBusyHermesOffersRetryWhichDeletesTheChat() = withFixture { vm, fixture ->
        val retry = hasText("Retry") and hasAnyAncestor(hasTestTag("native-feedback"))
        fixture.gatewayBusy = true
        compose.runOnIdle { vm.conversationAction("chat-b", "/api/session/delete") }
        await { compose.onAllNodes(retry).fetchSemanticsNodes().isNotEmpty() }
        assertTrue("Hermes still has the chat", fixture.sessions.containsKey("chat-b"))
        fixture.gatewayBusy = false
        compose.onNode(retry).performClick()
        await { !fixture.sessions.containsKey("chat-b") }
        assertEquals("", vm.ui.value.error)
    }

    @Test fun aBusyHermesOffersRetryWhichAddsTheProjectFolder() = withFixture { vm, fixture ->
        fun adds() = fixture.requests.count { it.string("method") == "projects.add_folder" }
        val retry = hasText("Retry") and hasAnyAncestor(hasTestTag("native-feedback"))
        fixture.gatewayBusy = true
        compose.runOnIdle { vm.action("/api/projects/folders/add", json("id" to "p_project_a", "path" to "C:/synthetic-workspace"), refresh = false) }
        await { compose.onAllNodes(retry).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, adds())
        fixture.gatewayBusy = false
        compose.onNode(retry).performClick()
        await { adds() == 1 }
        assertEquals("", vm.ui.value.error)
    }

    /** 217: a line only signing in fixes does not leave by itself. */
    @Test fun theRemovedPhoneLineStaysUntilTappedOrClosed() = withFixture { vm, _ ->
        compose.runOnIdle { flow<AppState>(vm, "_ui").value = vm.ui.value.copy(error = dev.hermes.android.data.DEVICE_REMOVED_ERROR) }
        val signIn = hasText("Sign in") and hasAnyAncestor(hasTestTag("native-feedback"))
        compose.waitUntil(10_000) { compose.onAllNodes(signIn).fetchSemanticsNodes().isNotEmpty() }
        compose.mainClock.advanceTimeBy(30_000)
        compose.waitForIdle()
        compose.onNode(signIn).assertExists()
        assertEquals(dev.hermes.android.data.DEVICE_REMOVED_ERROR, vm.ui.value.error)
    }

    @Test fun scheduleSavedUnconfiguredModelIsShownButNotOffered() = withFixture { vm, fixture ->
        val job = fixture.jobs.getValue("task-a").copy().put("provider", "old").put("model", "retired-model")
        compose.runOnIdle {
            cronForm(vm, job, emptyList(), "UTC", {}, format = ScheduleFormat(locale = java.util.Locale.US), modelWords = ScheduleModelWords(), effortWords = ScheduleEffortWords())
        }
        await { vm.form.value != null && vm.data.value["picker:models"] != null && compose.onAllNodesWithTag("form-choice:_model_choice").fetchSemanticsNodes().isNotEmpty() }
        val saved = scheduleModelValue("old", "retired-model")
        compose.onNodeWithTag("form-choice:_model_choice").performScrollTo().assertTextContains("Retired Model · Not set up").performClick()
        compose.onAllNodesWithTag("choice-option:Model:$saved").assertCountEquals(0)
        assertEquals(saved, vm.form.value!!.values[SCHEDULE_MODEL_FIELD])
        compose.onNodeWithText("Other Model · Configured provider").performClick()
        assertEquals(scheduleModelValue("fixture", "other-model"), vm.form.value!!.values[SCHEDULE_MODEL_FIELD])
    }

    @Test fun scheduleEditorEffortRecomputesFromModelAndSavesReasoningEffort() = withFixture { vm, fixture ->
        fixture.modelCapabilities["synthetic-model"] = json("reasoning_efforts" to JSONArray(listOf("low", "medium")), "can_disable_reasoning" to true)
        fixture.modelCapabilities["other-model"] = json("reasoning_efforts" to JSONArray(listOf("high")), "can_disable_reasoning" to false)
        val job = fixture.jobs.getValue("task-a").copy()
            .put("provider", "fixture").put("model", "synthetic-model").put("reasoning_effort", "medium")
        compose.runOnIdle {
            cronForm(vm, job, emptyList(), "UTC", {}, format = ScheduleFormat(locale = java.util.Locale.US), modelWords = ScheduleModelWords(), effortWords = ScheduleEffortWords())
        }
        await { vm.form.value != null && vm.data.value["picker:models"] != null && compose.onAllNodesWithTag("form-choice:_effort_choice").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("medium", vm.form.value!!.values[SCHEDULE_EFFORT_FIELD])

        compose.onNodeWithTag("form-choice:_effort_choice").performScrollTo().performClick()
        compose.onNodeWithTag("choice-option:Effort:").assertExists().assertTextContains("Same as chat")
        compose.onNodeWithTag("choice-option:Effort:none").assertTextContains("None")
        compose.onNodeWithTag("choice-option:Effort:low").assertTextContains("Low")
        compose.onNodeWithTag("choice-option:Effort:medium").assertTextContains("Medium")
        compose.onNodeWithTag("choice-option:Effort:medium").performClick()

        compose.onNodeWithTag("form-choice:_model_choice").performScrollTo().performClick()
        compose.onNodeWithText("Other Model · Configured provider").performClick()
        await { vm.form.value!!.values[SCHEDULE_MODEL_FIELD] == scheduleModelValue("fixture", "other-model") }
        compose.onNodeWithTag("form-choice:_effort_choice").performScrollTo().performClick()
        compose.onNodeWithTag("choice-option:Effort:medium").assertExists().assertTextContains("Medium (Unavailable)")
        compose.onNodeWithTag("choice-option:Effort:high").assertTextContains("High")
        compose.onNodeWithTag("choice-option:Effort:high").performClick()
        compose.onNodeWithText("Save", useUnmergedTree = true).performClick()
        await { vm.form.value == null && fixture.jobs.getValue("task-a").optString("reasoning_effort") == "high" }
        val update = fixture.requests.last { it.string("method") == "PUT" && it.string("path").endsWith("/api/cron/jobs/task-a") }
        val updates = update.getJSONObject("body").getJSONObject("updates")
        assertEquals("high", updates.optString("reasoning_effort"))
        assertEquals("other-model", updates.optString("model"))
        assertFalse("An unchanged provider stays out of the update", updates.has("provider"))
    }

    @Test fun scheduleCardShowsPinnedEffort() = withFixture(
        prepare = { _, fixture ->
            fixture.jobs.getValue("task-a").put("provider", "fixture").put("model", "synthetic-model").put("reasoning_effort", "xhigh")
        },
    ) { vm, _ ->
        compose.runOnIdle { vm.loadModelCatalog(); vm.tab("Tasks") } // the app reads the models at its start
        await { vm.data.value["crons"] != null && vm.data.value["picker:models"] != null }
        compose.onNodeWithTag("schedules-list").performScrollToNode(hasTestTag("schedule-card:task-a"))
        await { compose.onAllNodesWithTag("schedule-pinned:task-a", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("schedule-pinned:task-a", useUnmergedTree = true).assertTextContains("XHigh", substring = true)
    }

    @Test fun tasksDefaultToSchedulesShowInboxAndEmbedBoardWithoutADuplicateHeader() = withFixture(
        prepare = { vm, _ ->
            vm.storeData(INBOX_DATA_KEY, inboxJson(NativeInboxPage(
                listOf(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview", unread = true, running = false)),
                1,
            )))
        },
    ) { vm, _ ->
        compose.runOnIdle { vm.tab("Tasks") }
        await { vm.ui.value.tab == "Tasks" && compose.onAllNodesWithTag("inbox-section").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tasks-tab-schedules").assertIsSelected()
        compose.onNodeWithTag("tasks-tab-board").assertExists()
        val inbox = compose.onNodeWithTag("inbox-section").getUnclippedBoundsInRoot()
        compose.onNodeWithTag("schedule-card:task-a").assertExists()
        val card = compose.onNodeWithTag("schedule-card:task-a").getUnclippedBoundsInRoot()
        assertTrue("Inbox sits above schedule cards", inbox.bottom <= card.top)
        compose.onNodeWithTag("tasks-tab-board").performClick()
        await { compose.onAllNodesWithTag("kanban-screen").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tasks-tab-board").assertIsSelected()
        // The drawer's own Kanban tile may stay composed behind the page; the embedded Board must add no second Kanban title.
        compose.onAllNodes(hasText("Kanban") and !hasAnyAncestor(hasTestTag("navigation-tiles"))).assertCountEquals(0)
        await { compose.onAllNodesWithTag("kanban-new-task").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("kanban-new-task").assertExists()
        assertTrue("The Board tab has no create-schedule FAB", compose.onAllNodesWithTag("tasks-create").fetchSemanticsNodes().isEmpty())
        compose.onNodeWithTag("tasks-tab-schedules").performClick()
        await { compose.onAllNodesWithTag("inbox-section").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tasks-create").assertExists()
    }

    @Test fun drawerTilesSelectTheirPageAndRepeatedTasksTapsChangeOnlyTheTab() = withFixture(
        content = { vm, _ -> Box(Modifier.fillMaxSize()) { SidebarNavigation(vm) } },
    ) { vm, _ ->
        compose.onNodeWithTag("navigation-schedules").performClick()
        await { vm.ui.value.tab == "Tasks" && vm.ui.value.tasksTab == "Schedules" }
        compose.onNodeWithTag("navigation-kanban").performClick()
        await { vm.ui.value.tab == "Tasks" && vm.ui.value.tasksTab == "Board" }
        // Tasks was already showing in both directions: each tile still selects its own tab.
        compose.onNodeWithTag("navigation-schedules").performClick()
        await { vm.ui.value.tab == "Tasks" && vm.ui.value.tasksTab == "Schedules" }
        compose.onNodeWithTag("navigation-kanban").performClick()
        await { vm.ui.value.tab == "Tasks" && vm.ui.value.tasksTab == "Board" }

        compose.onNodeWithTag("navigation-vault").performClick()
        await { vm.ui.value.tab == "More" && vm.ui.value.morePage == "Vault" }
        compose.onNodeWithTag("navigation-settings").performClick()
        await { vm.ui.value.tab == "More" && vm.ui.value.morePage.isBlank() }

        compose.onNodeWithTag("navigation-bots").performClick()
        await { vm.ui.value.botModeEnabled && !vm.ui.value.botModeSwitching && vm.ui.value.tab == "More" && vm.ui.value.morePage == "Bots" }
        // Bots opens the roster; it does not toggle the mode off on a second tap.
        compose.onNodeWithTag("navigation-bots").performClick()
        compose.waitForIdle()
        assertTrue(vm.ui.value.botModeEnabled && vm.ui.value.tab == "More" && vm.ui.value.morePage == "Bots")
        compose.onNodeWithTag("navigation-memory").performClick()
        await { vm.ui.value.tab == "More" && vm.ui.value.morePage == "Memory" }
    }

    @Test fun inboxTapMarksReadAndOpensTheResultConversation() {
        val reads = mutableListOf<String>()
        val page = inboxJson(NativeInboxPage(
            listOf(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview", unread = true, running = false)),
            1,
        ))
        withFixture(
            prepare = { vm, _ -> vm.storeData(INBOX_DATA_KEY, page) },
            content = { vm, _ ->
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    SidebarNavigation(vm)
                    InboxSection(vm, markRead = { id ->
                        reads += id
                        json("session_id" to id, "unread" to false)
                    })
                }
            },
        ) { vm, _ ->
            compose.onNodeWithTag("navigation-inbox-count").assertExists().assertContentDescriptionContains("Unread results: 1")
            compose.onNodeWithTag("inbox-row:chat-b").performScrollTo().performClick()
            await { reads == listOf("chat-b") && vm.ui.value.tab == "Chat" && vm.chat.value.sessionId == "chat-b" }
            await { compose.onAllNodesWithTag("navigation-inbox-count").fetchSemanticsNodes().isEmpty() }
            compose.onAllNodesWithTag("inbox-unread:chat-b").assertCountEquals(0)
        }
    }

    @Test fun aResultThatComesInWhileTheListIsOpenCountsOnTheSchedulesTile() {
        fun page(vararg items: NativeInboxItem) = inboxJson(NativeInboxPage(items.toList(), items.count { it.unread }))
        fun jobs(lastRun: String) = json("jobs" to JSONArray().put(json("id" to "job-1", "name" to "Synthetic delivery", "deliver" to "inbox", "last_run_at" to lastRun)))
        val counted = hasTestTag("navigation-inbox-count") and hasAnyAncestor(hasTestTag("navigation-schedules"))
        withFixture(
            prepare = { vm, fixture ->
                fixture.inbox = page()
                vm.storeData("crons", jobs("2026-12-29T09:00:00+00:00"))
            },
            content = { vm, _ -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) { SidebarNavigation(vm); InboxSection(vm) } },
        ) { vm, fixture ->
            await { vm.data.value[INBOX_DATA_KEY]?.has("items") == true }
            compose.onAllNodes(counted, useUnmergedTree = true).assertCountEquals(0)
            fixture.inbox = page(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview", unread = true, running = false))
            compose.runOnUiThread { vm.storeData("crons", jobs("2026-12-29T15:00:00+00:00")) }
            await { compose.onAllNodes(counted, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            compose.onNodeWithTag("inbox-row:chat-b").assertExists()

            // The next result comes in while a read is on its way that knows nothing of it.
            fixture.holdAnswerOf = "inbox.list"
            compose.runOnUiThread { vm.storeData("crons", jobs("2026-12-29T15:05:00+00:00")) }
            await { fixture.hasHeldAcknowledgement() }
            fixture.holdAnswerOf = ""
            fixture.inbox = page(NativeInboxItem("chat-c", "job-1", "Synthetic delivery", 1_700_000_300.0, "Later preview", unread = true, running = false))
            compose.runOnUiThread { vm.storeData("crons", jobs("2026-12-29T15:10:00+00:00")) }
            compose.waitForIdle()
            fixture.releaseHeldOnly()
            await { compose.onAllNodesWithTag("inbox-row:chat-c").fetchSemanticsNodes().size == 1 }
        }
    }

    /** Audit 199: the list was being read when he opened a result; the older answer must not bring its mark back. */
    @Test fun aListReadThatWasOnItsWayKeepsAnOpenedResultRead() {
        fun jobs(lastRun: String) = json("jobs" to JSONArray().put(json("id" to "job-1", "name" to "Synthetic delivery", "deliver" to "inbox", "last_run_at" to lastRun)))
        var told = false
        withFixture(
            prepare = { vm, fixture ->
                fixture.inbox = inboxJson(NativeInboxPage(listOf(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview", unread = true, running = false)), 1))
                vm.storeData("crons", jobs("2026-12-29T09:00:00+00:00"))
            },
            content = { vm, fixture -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                SidebarNavigation(vm)
                InboxSection(vm, markRead = {
                    kotlinx.coroutines.withContext(Dispatchers.IO) { fixture.releaseHeldOnly() }
                    while (vm.data.value[INBOX_DATA_KEY]?.optBoolean("_loading") == true) kotlinx.coroutines.delay(20)
                    told = true
                    json("unread" to false)
                })
            } },
        ) { vm, fixture ->
            await { compose.onAllNodesWithTag("inbox-unread:chat-b", useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
            fixture.holdAnswerOf = "inbox.list"
            compose.runOnUiThread { vm.storeData("crons", jobs("2026-12-29T15:00:00+00:00")) }
            await { fixture.hasHeldAcknowledgement() }
            fixture.holdAnswerOf = ""
            compose.onNodeWithTag("inbox-row:chat-b").performScrollTo().performClick()
            await { told }
            compose.waitForIdle()
            assertEquals("the opened result stays read", 0, vm.data.value[INBOX_DATA_KEY]?.optInt("unread_count", -1))
        }
    }

    /** Audit 199: Hermes moves a daily schedule to tomorrow before it runs it, so the open list follows the run itself to its end. */
    @Test fun aRunForTheInboxIsFollowedToItsEndWhileTheListIsOpen() {
        val counted = hasTestTag("navigation-inbox-count") and hasAnyAncestor(hasTestTag("navigation-schedules"))
        val job = json("id" to "job-1", "name" to "Synthetic delivery", "deliver" to "inbox", "enabled" to true, "state" to "scheduled",
            "last_run_at" to "2026-12-29T09:00:00+00:00", "next_run_at" to java.time.Instant.now().plusSeconds(86_000).toString(), "live_execution" to json("status" to "running"))
        withFixture(prepare = { vm, fixture ->
            fixture.inbox = inboxJson(NativeInboxPage(emptyList(), 0))
            fixture.jobs["job-1"] = job
            vm.storeData("crons", json("jobs" to JSONArray().put(JSONObject(job.toString()))))
        }) { vm, fixture ->
            compose.runOnIdle { if (!vm.ui.value.showSessions) vm.toggleSessions() }
            await { compose.onAllNodesWithTag("navigation-schedules").fetchSemanticsNodes().isNotEmpty() && vm.data.value[INBOX_DATA_KEY]?.has("items") == true }
            compose.onAllNodes(counted, useUnmergedTree = true).assertCountEquals(0)
            // Hermes ends the failed run, its report still waits in the queue.
            fixture.jobs["job-1"] = JSONObject(job.toString()).put("last_run_at", "2026-12-29T15:00:00+00:00").put("last_status", "error").put("latest_execution", json("delivery_outcome" to "queued")).apply { remove("live_execution") }
            compose.waitUntil(45_000) { vm.data.value["crons"].let { "queued" in it.toString() && vm.data.value[INBOX_DATA_KEY]?.optString("_runs") == inboxRuns(it) } }
            compose.onAllNodes(counted, useUnmergedTree = true).assertCountEquals(0)
            fixture.inbox = inboxJson(NativeInboxPage(listOf(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview", unread = true, running = false)), 1))
            fixture.jobs["job-1"] = JSONObject(fixture.jobs.getValue("job-1").toString()).put("latest_execution", json("delivery_outcome" to "delivered"))
            compose.waitUntil(45_000) { compose.onAllNodes(counted, useUnmergedTree = true).fetchSemanticsNodes().size == 1 }
        }
    }

    @Test fun inboxReadFailureRestoresTheRowAndBadgeTogether() {
        val page = inboxJson(NativeInboxPage(
            listOf(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview", unread = true, running = false)),
            1,
        ))
        withFixture(
            prepare = { vm, _ -> vm.storeData(INBOX_DATA_KEY, page) },
            content = { vm, _ ->
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    SidebarNavigation(vm)
                    InboxSection(vm, markRead = { throw IOException("Synthetic offline") })
                }
            },
        ) { vm, _ ->
            compose.onNodeWithTag("inbox-row:chat-b").performScrollTo().performClick()
            await { vm.ui.value.notice.isNotBlank() }
            compose.onNodeWithTag("navigation-inbox-count").assertExists().assertContentDescriptionContains("Unread results: 1")
            compose.onNodeWithTag("inbox-unread:chat-b", useUnmergedTree = true).assertExists()
        }
    }

    /** Audit 204: he opened a result and switched the profile before Hermes refused the read mark. The other profile's list is none of it. */
    @Test fun aReadRefusedAfterAProfileSwitchLeavesTheOtherProfilesInboxAlone() {
        val refuse = kotlinx.coroutines.CompletableDeferred<Unit>(); var asked = false; var ended = false
        withFixture(
            prepare = { vm, fixture ->
                vm.profileSwitchClientFactoryForTest = { auth -> fixture.freshClientFor(auth, app.auth) }
                vm.storeData(INBOX_DATA_KEY, inboxJson(NativeInboxPage(listOf(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview", unread = true, running = false)), 1)))
            },
            content = { vm, _ -> if (vm.ui.collectAsState().value.profile == "default") InboxSection(vm, markRead = {
                asked = true
                try { refuse.await() } finally { ended = true }
                throw IOException("Synthetic offline")
            }) },
        ) { vm, _ ->
            compose.onNodeWithTag("inbox-row:chat-b").performClick()
            await { asked && vm.chat.value.sessionId == "chat-b" }
            compose.runOnIdle { vm.switchProfile("coder") }
            await { vm.client?.scope?.profile == "coder" && vm.ui.value.profile == "coder" }
            compose.runOnIdle { assertEquals(null, vm.data.value[INBOX_DATA_KEY]); refuse.complete(Unit) }
            await { ended }
            compose.waitForIdle()
            assertFalse("the first profile's results stay with it", vm.data.value[INBOX_DATA_KEY].toString().contains("Synthetic delivery"))
            assertFalse("nor does it say anything here", vm.ui.value.notice.startsWith("Couldn't update this result"))
        }
    }

    @Test fun inboxAskOpensANewChatWithThePreviewQuotedAndNeverSends() {
        val page = inboxJson(NativeInboxPage(
            listOf(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview line", unread = false, running = false)),
            0,
        ))
        withFixture(
            prepare = { vm, _ -> vm.storeData(INBOX_DATA_KEY, page) },
            content = { vm, _ -> InboxSection(vm, markRead = { json("unread" to false) }) },
        ) { vm, fixture ->
            compose.onNodeWithTag("inbox-ask:chat-b").performClick()
            await { vm.chat.value.sessionId != "chat-b" && vm.composer.value.text.contains("> Synthetic preview line") }
            assertTrue("Ask about this quotes the preview", vm.composer.value.text.contains("> Synthetic preview line"))
            assertEquals(0, fixture.nativeSocketMethods.count { it.second == "prompt.submit" })
            assertTrue("Ask about this never sends a message", fixture.requests.none { it.string("method") == "POST" && it.string("path").endsWith("/messages") })
        }
    }

    /** 324: a run still going is a dot on its Inbox row, not the word. */
    @Test fun aRunningDeliveryShowsADotNotTheWord() {
        val page = inboxJson(NativeInboxPage(
            listOf(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "Synthetic preview", unread = false, running = true)),
            0,
        ))
        withFixture(
            prepare = { vm, _ -> vm.storeData(INBOX_DATA_KEY, page) },
            content = { vm, _ -> InboxSection(vm, markRead = { json("unread" to false) }) },
        ) { _, _ ->
            compose.onNode(hasTestTag("status-dot") and androidx.compose.ui.test.hasContentDescription("Running"), useUnmergedTree = true).assertExists()
            compose.onNodeWithText("Running").assertDoesNotExist()
        }
    }

    @Test fun inboxAskWithABlankPreviewOpensAChatWithoutABogusQuote() {
        val page = inboxJson(NativeInboxPage(
            listOf(NativeInboxItem("chat-b", "job-1", "Synthetic delivery", 1_700_000_000.0, "", unread = false, running = false)),
            0,
        ))
        withFixture(
            prepare = { vm, _ -> vm.storeData(INBOX_DATA_KEY, page) },
            content = { vm, _ -> InboxSection(vm, markRead = { json("unread" to false) }) },
        ) { vm, _ ->
            compose.onNodeWithTag("inbox-ask:chat-b").performClick()
            await { vm.chat.value.sessionId != "chat-b" && !vm.ui.value.newChatOpening }
            assertTrue("A blank preview never creates a quote", vm.composer.value.text.isBlank())
        }
    }

    @Test fun plainNewChatReportsTheReusedEmptyShellToCallers() = withFixture(
        prepare = { vm, _ ->
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true, newChatOpening = false, newChatError = "")
        },
        content = { _, _ -> Box(Modifier.fillMaxSize()) },
    ) { vm, fixture ->
        var first: Job? = null
        compose.runOnIdle { first = vm.newChat() }
        runBlocking { first!!.join() }
        await { vm.chat.value.sessionId.startsWith("new-") && vm.chat.value.projectionReady && !vm.ui.value.newChatOpening }
        val shell = vm.chat.value.sessionId
        val creates = fixture.requests.count { it.string("method") == "session.create" }

        // Returning to the blank initial composer resumes the remembered shell through resumeInitialChat().
        compose.runOnIdle {
            field(vm, "sourceScope", null)
            flow<ChatState>(vm, "_chat").value = ChatState()
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(tab = "Chat", initialChatReady = true, newChatOpening = false, newChatError = "")
        }
        val resumed = AtomicReference<String>()
        var second: Job? = null
        compose.runOnIdle { second = vm.newChat(onOpened = { resumed.set(it) }) }
        runBlocking { second!!.join() }
        await { resumed.get() == shell && vm.chat.value.sessionId == shell && vm.chat.value.projectionReady }
        assertEquals(shell, resumed.get())

        // A plain New chat while the empty shell is open reuses it instead of making another chat.
        val reused = AtomicReference<String>()
        var third: Job? = null
        compose.runOnIdle { third = vm.newChat(onOpened = { reused.set(it) }) }
        runBlocking { third!!.join() }
        await { reused.get() == shell && vm.chat.value.sessionId == shell && !vm.ui.value.newChatOpening }
        assertEquals(shell, reused.get())
        assertEquals("Plain New chat reuses its empty shell instead of creating another", creates,
            fixture.requests.count { it.string("method") == "session.create" })
    }

    private fun pngBytes(): ByteArray {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.rgb(200, 160, 40)) }
        return java.io.ByteArrayOutputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out); bitmap.recycle(); out.toByteArray() }
    }

    @Test fun imageHeavyFolderAutoSelectsGridAndTheMenuOverridesIt() {
        val png = pngBytes()
        withFixture(
            prepare = { _, fixture ->
                fixture.workspaceFiles["one.png"] = "synthetic"
                fixture.workspaceFiles["two.png"] = "synthetic"
                fixture.workspaceFiles["three.png"] = "synthetic"
                listOf("one.png", "two.png", "three.png").forEach { fixture.downloads["C:/synthetic-workspace/$it"] = png }
            },
        ) { vm, _ ->
            compose.runOnIdle { vm.navigate("Files") }
            await { vm.data.value["files"] != null && compose.onAllNodesWithTag("files-grid").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithTag("file-grid:C:/synthetic-workspace/one.png").assertExists()
            // The fixture lists a shortcut under its target's path, so both folders share this path and tag.
            compose.onAllNodesWithTag("file-grid:C:/synthetic-workspace/research").assertCountEquals(2)
            assertTrue(compose.onAllNodes(hasTestTag("file-thumbnail-placeholder:C:/synthetic-workspace/one.png") or hasTestTag("file-thumbnail-loaded:C:/synthetic-workspace/one.png"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
            compose.onNodeWithTag("files-view-toggle").assertContentDescriptionContains("List view").performClick()
            await { compose.onAllNodesWithTag("files-list").fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithTag("files-grid").assertCountEquals(0)
            compose.onNodeWithTag("files-view-toggle").assertContentDescriptionContains("Grid view").performClick()
            await { compose.onAllNodesWithTag("files-grid").fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test fun imageRowShowsAPlaceholderAndThenALoadedThumbnail() {
        val png = pngBytes()
        val missing = "C:/synthetic-workspace/missing.png"
        val photo = "C:/synthetic-workspace/photo.png"
        withFixture(
            prepare = { _, fixture -> fixture.downloads[photo] = png },
            content = { vm, fixture ->
                val scope = fixture.scope.session("chat-a")
                Column {
                    FileThumbnail(vm, scope, json("name" to "missing.png", "path" to missing, "size" to 1), Modifier.size(96.dp), allowNetwork = false)
                    FileThumbnail(vm, scope, json("name" to "photo.png", "path" to photo, "size" to png.size), Modifier.size(96.dp), allowNetwork = true)
                }
            },
        ) { _, fixture ->
            compose.onNodeWithTag("file-thumbnail-placeholder:$missing", useUnmergedTree = true).assertExists()
            await { compose.onAllNodesWithTag("file-thumbnail-loaded:$photo", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
            assertTrue(fixture.fileRequests.any { it.contains("/api/files/download") && it.contains("photo.png") })
        }
    }

    @Test fun askBeaconAboutThisDownloadsAndAttachesWithoutSending() {
        val path = "C:/synthetic-workspace/notes.md"
        val previousStore = ChatAttachmentStore.dir
        val store = java.io.File(app.filesDir, "batch4-ask-${System.nanoTime()}")
        withFixture(prepare = { _, fixture -> fixture.downloads[path] = "Synthetic attachment".toByteArray() }) { vm, fixture ->
            try {
                // The first chat file on a fresh phone must not mistake the not-yet-created store folder for zero free space.
                ChatAttachmentStore.dir = store
                compose.runOnIdle { vm.navigate("Files") }
                await { compose.onAllNodesWithText("notes.md").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithTag("file-actions:$path").performClick()
                compose.onNodeWithTag("file-ask:$path").performClick()
                try {
                    await { vm.ui.value.tab == "Chat" && vm.attachments.value.any { it.optString("name") == "notes.md" } }
                } catch (error: Throwable) {
                    throw AssertionError("Ask about this did not attach: tab=${vm.ui.value.tab}, chat=${vm.chat.value.sessionId}, " +
                        "notice=${vm.ui.value.notice}, error=${vm.ui.value.error}, newChatError=${vm.ui.value.newChatError}, " +
                        "attachments=${vm.attachments.value}, preparing=${vm.attachmentPreparation.value}, fileRequests=${fixture.fileRequests}", error)
                }
                val attached = vm.attachments.value.single { it.optString("name") == "notes.md" }
                assertTrue("The file uses the kept attachment store", attached.optBoolean("staged_file"))
                assertTrue(ChatAttachmentStore.file(attached, vm.authenticatedScope())?.isFile == true)
                assertTrue(vm.composer.value.text.isBlank())
                assertEquals(0, fixture.nativeSocketMethods.count { it.second == "prompt.submit" })
                assertTrue("Ask never sends the draft", fixture.requests.none { it.string("method") == "POST" && it.string("path").endsWith("/messages") })
                compose.runOnIdle { ChatAttachmentStore.delete(attached) }
            } finally {
                ChatAttachmentStore.dir = previousStore
                store.deleteRecursively()
            }
        }
    }

    @Test fun askBeaconDownloadFailureStaysInFiles() {
        val path = "C:/synthetic-workspace/notes.md"
        withFixture { vm, fixture ->
            compose.runOnIdle { vm.navigate("Files") }
            await { compose.onAllNodesWithText("notes.md").fetchSemanticsNodes().isNotEmpty() }
            val creates = fixture.nativeSocketMethods.count { it.second == "session.create" }
            compose.onNodeWithTag("file-actions:$path").performClick()
            compose.onNodeWithTag("file-ask:$path").performClick()
            await { fixture.fileRequests.any { it.contains("notes.md") } && vm.ui.value.notice.isNotBlank() }
            assertEquals("Spaces", vm.ui.value.tab)
            assertTrue(vm.attachments.value.isEmpty())
            assertEquals(creates, fixture.nativeSocketMethods.count { it.second == "session.create" })
            assertFalse(vm.composer.value.text.isNotBlank())
        }
    }
}
