package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.AppState
import dev.hermes.android.BeaconApplication
import dev.hermes.android.BeaconTheme
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import dev.hermes.android.NativeExperienceFixture
import dev.hermes.android.preferences
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.json.JSONArray
import org.junit.Rule
import org.junit.Test

/** Real internal History composables rendered with synthetic data for rows 49, 50, 107 and 108. */
class Batch3HistoryComposeTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        val fixture = NativeExperienceFixture()
        val store = ViewModelStore()
        val scope = fixture.scope.session("chat-a")
        lateinit var vm: BeaconViewModel
        var constructed: BeaconViewModel? = null
        try {
            runBlocking {
                app.preferences.edit { it[stringPreferencesKey("origin")] = ""; it.remove(stringPreferencesKey("busy_send_action")) }
                app.auth.persist(fixture.client.auth)
            }
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            constructed = vm
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", scope)
                flow<AppState>(vm, "_ui").value = AppState(origin = scope.origin, owner = scope.owner, profile = scope.profile,
                    authenticated = true, connected = true, restoringSession = false)
                val snapshot = fixture.snapshot("chat-a").apply { remove("runtime_session_id"); put("model_provider", string("provider")) }
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Synthetic chat", raw = snapshot,
                    messages = snapshot.rows("messages").mapIndexed { index, row -> Message.from(row, index, "chat-a") }, projectionReady = true)
            }
            block(vm, fixture)
        } finally {
            compose.runOnUiThread { constructed?.client?.closeNative(); store.clear(); fixture.client.closeNative() }
            runBlocking {
                app.auth.remove(fixture.scope.origin)
                app.preferences.updateData { prior }
            }
        }
    }

    private fun fixtureEmptyChat(id: String) = json(
        "session_id" to "runtime-$id", "stored_session_id" to id,
        "info" to json("title" to "Empty $id", "model" to "synthetic-model", "provider" to "fixture",
            "cwd" to "C:/synthetic-workspace", "yolo" to false, "source" to "android", "hidden" to false, "archived" to false),
        "messages" to JSONArray(), "running" to false,
    )

    private fun listedChat(id: String, count: Int) = json(
        "id" to id, "stored_session_id" to id, "session_id" to id, "title" to "Chat $id",
        "profile" to "default", "source" to "android", "message_count" to count,
        "archived" to false, "hidden" to false, "last_active" to 1_700_000_000.0,
    )

    /** Where every chip fits, on the unfolded phone, nothing scrolls. */
    private val PhoneWide = Modifier.width(360.dp)

    private fun render(content: @Composable () -> Unit) {
        compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { content() } } }
    }

    @Test fun folderChipsRenderEveryFolderKindWithCountAndNoArchivedChip() {
        val folders = historyFolders(listOf("default", "coder"), unreadCount = 3)
        render {
            FolderChips(folders, isSelected = { it.kind == HistoryFolderKind.Unread }, onSelect = {}, modifier = PhoneWide)
        }
        compose.onNodeWithTag("history-folder:all").assertIsDisplayed()
        compose.onNodeWithTag("history-folder:unread").assertIsDisplayed().assertIsSelected()
        compose.onNodeWithText("Unread (3)").assertIsDisplayed()
        compose.onNodeWithTag("history-folder:threads").assertExists()
        compose.onNodeWithTag("history-folder:pinned").assertExists()
        compose.onNodeWithTag("history-folder:profile:default").assertExists()
        compose.onNodeWithTag("history-folder:profile:coder").assertExists()
        compose.onNodeWithTag("history-folder:jobs").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Archived").assertDoesNotExist()
    }

    @Test fun singleProfileOmitsProfileChipsAndNoUnreadChatsShowNoCount() {
        val folders = historyFolders(listOf("default"), unreadCount = 0)
        render { FolderChips(folders, isSelected = { false }, onSelect = {}) }
        compose.onNodeWithTag("history-folder:all").assertIsDisplayed()
        compose.onNodeWithText("Unread").assertIsDisplayed()
        compose.onNodeWithTag("history-folder:profile:default").assertDoesNotExist()
    }

    @Test fun folderChipTapsFireTheSelectedProfile() {
        val folders = historyFolders(listOf("default", "coder"), unreadCount = 1)
        var selected: HistoryFolder? = null
        render { FolderChips(folders, isSelected = { false }, onSelect = { selected = it }, modifier = PhoneWide) }
        compose.onNodeWithTag("history-folder:profile:coder").performScrollTo().performClick()
        assertEquals(HistoryFolderKind.Profile, selected?.kind)
        assertEquals("coder", selected?.profile)
    }

    @Test fun quickSwitcherRendersRealRowsInRecentOrderAndSelectsAChat() {
        val rows = listOf(
            json("id" to "chat-1", "title" to "Older chat", "source" to "android", "profile" to "default", "last_active" to 1_700_000_100.0),
            json("id" to "chat-2", "title" to "Newest chat", "source" to "android", "profile" to "default", "last_active" to 1_700_000_300.0),
            json("id" to "chat-2", "title" to "Duplicate chat", "source" to "android", "profile" to "default", "last_active" to 1_700_000_200.0),
            json("id" to "chat-3", "title" to "Open chat", "source" to "android", "profile" to "default", "last_active" to 1_700_000_400.0),
        )
        val entries = quickSwitcherEntries(rows, "default", "chat-3", "beacon-chat", "Beacon")
        assertEquals(listOf("beacon-chat", "chat-2", "chat-1"), entries.map { it.id })
        var picked: QuickSwitchEntry? = null
        var closed = false
        render { QuickSwitcher(entries, onSelect = { picked = it }, onDismiss = { closed = true }) }
        compose.onNodeWithTag("quick-switcher").assertIsDisplayed()
        Espresso.pressBack()
        compose.runOnIdle { assertTrue("Back closes the switcher", closed) }
        compose.onNodeWithTag("quick-switch:beacon-chat").assertIsDisplayed()
        compose.onNodeWithTag("quick-switch:chat-2").assertIsDisplayed()
        compose.onNodeWithTag("quick-switch:chat-1").assertIsDisplayed()
        compose.onNodeWithTag("quick-switch:chat-3").assertDoesNotExist()
        compose.onNodeWithTag("quick-switch:chat-2").performClick()
        assertEquals("chat-2", picked?.id)
        assertFalse(picked?.isBeacon == true)
    }

    @Test fun removableFilterChipsRenderAndArchivedChipFiresRemoval() {
        val chips = historyFilterChips(allProfiles = true, archived = true, order = HistoryOrder.Title, hidden = setOf("webui"))
        var removed: HistoryFilterChip? = null
        render { HistoryFilterChips(chips, onRemove = { removed = it }) }
        compose.onNodeWithTag("history-filter-chip:archived").assertIsDisplayed().performClick()
        assertEquals(HistoryFilterChipKind.Archived, removed?.kind)
        compose.onNodeWithTag("history-filter-chip:all-profiles").assertExists()
        compose.onNodeWithTag("history-filter-chip:sort").assertExists()
        compose.onNodeWithTag("history-filter-chip:source:webui").assertExists()
    }

    @Test fun historySearchSkeletonAndFailedProfileRetryRender() {
        var retried: String? = null
        render {
            Column {
                HistorySearchSkeleton()
                HistoryFailedProfileRow("coder", "Coder", onRetry = { retried = it })
            }
        }
        compose.onNodeWithTag("history-search-skeleton").assertExists()
        compose.onNodeWithTag("history-unreadable:coder").assertIsDisplayed()
        compose.onNodeWithTag("history-retry:coder").performClick()
        assertEquals("coder", retried)
    }

    @Test fun clearEmptyChatsSendsOnlyUnusedChatsAndRemovesOnlyDeletedRows() = withFixture { vm, fixture ->
        fixture.sessions["empty-a"] = fixtureEmptyChat("empty-a")
        fixture.sessions["reset-b"] = fixtureEmptyChat("reset-b").apply { getJSONObject("info").put("_lineage_ids", JSONArray(listOf("long-b", "reset-b"))) }
        fixture.sessions["pinned-c"] = fixtureEmptyChat("pinned-c").apply { getJSONObject("info").put("pinned", true) }
        fixture.sessions["undone-d"] = fixtureEmptyChat("undone-d").apply { getJSONObject("info").put("rewind_count", 1) }
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(sessions = listOf(listedChat("empty-a", 0), listedChat("chat-a", 2)))
            vm.clearEmptyChats(allProfiles = false)
        }
        compose.waitUntil(15_000) {
            fixture.requests.any { it.string("path") == "/api/sessions/bulk-delete" } && !fixture.sessions.containsKey("empty-a") &&
                vm.ui.value.sessions.none { it.string("id") == "empty-a" }
        }
        val request = fixture.requests.single { it.string("path") == "/api/sessions/bulk-delete" }
        assertEquals("POST", request.string("method"))
        val ids = request.getJSONObject("body").getJSONArray("ids")
        assertEquals(listOf("empty-a"), (0 until ids.length()).map(ids::getString))
        assertTrue(fixture.sessions.containsKey("chat-a"))
        assertFalse(fixture.requests.any { it.string("method") == "DELETE" && it.string("path") == "/api/sessions/empty" })
    }

    /** Row 237: several chats are picked and deleted together; exactly the picked rows are sent, and the menu alone reads nothing for Clear. */
    @Test fun severalPickedChatsAreDeletedTogetherAndTheMenuReadsNothing() = withFixture { vm, fixture ->
        for (id in listOf("pick-a", "pick-b", "keep-c")) fixture.sessions[id] = fixtureEmptyChat(id)
        for (id in listOf("pick-a", "pick-b", "keep-c")) fixture.sessions.getValue(id).put("messages", JSONArray().put(json("role" to "user", "content" to "Synthetic", "row_id" to 1)))
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(showSessions = true,
                sessions = listOf(listedChat("pick-a", 2), listedChat("pick-b", 2), listedChat("keep-c", 2)))
        }
        render { SessionList(vm) }
        val list = compose.onNode(hasScrollToNodeAction())
        fun shown(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        compose.onNodeWithTag("history-filter").performScrollTo().performClick()
        compose.onNodeWithTag("history-clear-empty").performScrollTo().assertIsDisplayed()
        Thread.sleep(500)
        assertFalse("the menu reads no chats", fixture.requests.any { it.string("path") == "/api/sessions" && it.string("query").let { q -> "min_messages=0" in q && "exclude_sources" in q } })
        Espresso.pressBack()
        compose.waitUntil(5_000) { !shown("history-clear-empty") }

        list.performScrollToNode(hasTestTag("history-row:pick-a"))
        compose.onNodeWithTag("history-row:pick-a").performTouchInput { longClick() }
        compose.onNodeWithTag("conversation-select").performScrollTo().performClick()
        compose.waitUntil(5_000) { shown("history-selection") }
        for (id in listOf("pick-b", "keep-c", "keep-c")) {
            list.performScrollToNode(hasTestTag("history-row:$id"))
            compose.onNodeWithTag("history-row:$id").performClick()
        }
        compose.onNodeWithText("Selected 2").assertIsDisplayed()
        assertEquals("a tap picks, it opens nothing", "chat-a", vm.chat.value.sessionId)
        compose.onNodeWithTag("history-selection-delete").performClick()
        assertFalse("nothing goes before the answer", fixture.requests.any { it.string("path") == "/api/sessions/bulk-delete" })
        compose.onNodeWithTag("history-selection-delete-confirm").performClick()
        compose.waitUntil(15_000) { !fixture.sessions.containsKey("pick-a") && !fixture.sessions.containsKey("pick-b") && !shown("history-row:pick-a") }
        val ids = fixture.requests.single { it.string("path") == "/api/sessions/bulk-delete" }.getJSONObject("body").getJSONArray("ids")
        assertEquals(setOf("pick-a", "pick-b"), (0 until ids.length()).map(ids::getString).toSet())
        assertTrue("the chat not picked stays", fixture.sessions.containsKey("keep-c"))
        assertFalse("the list opens chats again", shown("history-selection"))
    }

    /** Row 237 for the eye: the picking bar and its question, English and Arabic, dark and light. PNGs: external files `history-pick`. */
    @Test fun thePickingBarAndItsQuestionArePictured() = withFixture { vm, fixture ->
        for (id in listOf("pick-a", "pick-b", "keep-c")) fixture.sessions[id] = fixtureEmptyChat(id).put("messages", JSONArray().put(json("role" to "user", "content" to "Synthetic", "row_id" to 1)))
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(showSessions = true,
                sessions = listOf(listedChat("pick-a", 2), listedChat("pick-b", 2), listedChat("keep-c", 2)))
        }
        val arabic = mutableStateOf(false)
        val dark = mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalLayoutDirection provides if (arabic.value) LayoutDirection.Rtl else LayoutDirection.Ltr) {
                NativeLocalization(if (arabic.value) "ar" else "en") { BeaconTheme(dark = dark.value) { Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { SessionList(vm) } } }
            }
        }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("history-row:pick-a"))
        compose.onNodeWithTag("history-row:pick-a").performTouchInput { longClick() }
        compose.onNodeWithTag("conversation-select").performScrollTo().performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("history-selection").fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("history-row:pick-b"))
        compose.onNodeWithTag("history-row:pick-b").performClick()
        val folder = requireNotNull(app.getExternalFilesDir("history-pick"))
        val screen = InstrumentationRegistry.getInstrumentation().uiAutomation
        for (question in listOf(false, true)) {
            if (question) compose.onNodeWithTag("history-selection-delete").performClick()
            compose.onNodeWithTag(if (question) "history-selection-delete-confirm" else "history-selection").assertIsDisplayed()
            for (language in listOf(false, true)) for (look in listOf(true, false)) {
                compose.runOnIdle { arabic.value = language; dark.value = look }
                compose.waitForIdle()
                screen.waitForIdle(400, 4_000)
                val picture = requireNotNull(screen.takeScreenshot())
                File(folder, "${if (question) "question" else "bar"}-${if (language) "ar" else "en"}-${if (look) "dark" else "light"}.png").outputStream()
                    .use { assertTrue(picture.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                picture.recycle()
            }
        }
    }

    /** Many marks go out one at a time, the rows change at the tap, and the list is read once at the end. */
    @Test fun markAllReadAsksForOneChatAtATimeAndReadsTheListOnce() = withFixture { vm, fixture ->
        val ids = (1..6).map { "unread-$it" }
        for (id in ids) fixture.sessions[id] = fixtureEmptyChat(id).put("messages", JSONArray().put(json("role" to "user", "content" to "Synthetic", "row_id" to 1)))
        fixture.sessionReadDelayMs = 300
        fixture.requests.clear()
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(sessions = ids.map { listedChat(it, 1).put("last_read_at", 0.0).put("unread", true) })
            vm.markAllRead(allProfiles = false)
        }
        compose.waitUntil(5_000) { vm.ui.value.sessions.none { it.optBoolean("unread") } }
        fun marks() = fixture.requests.filter { it.string("method") == "PATCH" && it.string("path").startsWith("/api/sessions/unread-") }
        assertTrue("the rows change before Hermes has answered", marks().size < ids.size)
        compose.waitUntil(30_000) { marks().size == ids.size }
        compose.waitUntil(15_000) { fixture.requests.any { it.string("path") == "/api/sessions" && it.getLong("at") >= marks().last().getLong("at") } }
        Thread.sleep(500)
        val began = marks().map { it.getLong("at") }.sorted()
        assertTrue("one after the other: $began", began.zipWithNext().all { (a, b) -> b - a >= 300 })
        assertEquals("one list read", 1, fixture.requests.count { it.string("path") == "/api/sessions" && "min_messages=1" in it.string("query") })
    }

    /** The tap waits for the read its own press started; it does not ask for the chat a second time. */
    @Test fun aTapTakesOverTheReadItsPressStarted() = withFixture { vm, fixture ->
        fixture.holdMessagesOf = "chat-b"
        try {
            compose.runOnIdle { vm.pressChat(listedChat("chat-b", 2)) }
            assertTrue("the press asks for the chat", fixture.messagesHeld.await(15, java.util.concurrent.TimeUnit.SECONDS))
            compose.runOnIdle { vm.selectSession("chat-b") }
            compose.waitUntil(15_000) { vm.chat.value.sessionId == "chat-b" }
            Thread.sleep(500)
            assertEquals("one read of the chat", 1, fixture.requests.count { it.string("method") == "GET" && it.string("path") == "/api/sessions/chat-b/messages" })
        } finally { fixture.releaseMessages.countDown() }
        compose.waitUntil(15_000) { vm.chat.value.run { sessionId == "chat-b" && messages.isNotEmpty() && !reading } }
    }

    @Test fun historyRowAccessibilityActionsIncludeReadState() = withFixture { vm, _ ->
        val unreadState = mutableStateOf(true)
        var actions: List<RowAccessibilityAction> = emptyList()
        var clicked = 0
        render {
            val current = conversationRowAccessibilityActions(
                vm, listedChat("chat-a", 2), "default", busy = false, changingProject = false, projectRecord = null, touchExploration = false,
                unread = unreadState.value,
                onPin = {}, onUnread = { clicked += 1 }, onRename = {}, onProject = {}, onArchive = {}, onDelete = {},
            )
            SideEffect { actions = current }
        }
        compose.waitForIdle()
        assertEquals("Mark read", actions.first { it.label == "Mark read" }.label)
        actions.first { it.label == "Mark read" }.onClick()
        assertEquals(1, clicked)
        compose.runOnIdle { unreadState.value = false }
        compose.waitForIdle()
        assertEquals("Mark unread", actions.first { it.label == "Mark unread" }.label)
        actions.first { it.label == "Mark unread" }.onClick()
        assertEquals(2, clicked)
    }

    @Test fun viewingAnExplicitlyUnreadChatClearsItsReadWatermark() = withFixture { vm, fixture ->
        val row = listedChat("chat-a", 2).apply {
            put("last_active", 1_700_001_000.0)
            put("last_read_at", 1_700_001_000.0)
        }
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = flow<AppState>(vm, "_ui").value.copy(sessions = listOf(row))
            vm.setChatUnread("default", "chat-a", unread = true)
        }
        compose.waitUntil(15_000) {
            val current = vm.ui.value.sessions.firstOrNull { it.string("id") == "chat-a" }
            current?.optDouble("last_read_at") == 0.0 && fixture.requests.any {
                it.string("path") == "/api/sessions/chat-a" && it.string("method") == "PATCH" &&
                    it.getJSONObject("body").optBoolean("unread") == true
            }
        }
        val latest = requireNotNull(vm.chat.value.messages.lastOrNull { (it.role == "user" || it.role == "assistant") && it.text.isNotBlank() })
        compose.runOnIdle { vm.noteChatViewed("chat-a", latest) }
        compose.waitUntil(15_000) {
            val current = vm.ui.value.sessions.firstOrNull { it.string("id") == "chat-a" }
            current != null && current.optDouble("last_read_at") > 0.0 && fixture.requests.count {
                it.string("path") == "/api/sessions/chat-a" && it.string("method") == "PATCH" &&
                    it.getJSONObject("body").has("unread") && !it.getJSONObject("body").getBoolean("unread")
            } == 1
        }
        val current = vm.ui.value.sessions.first { it.string("id") == "chat-a" }
        assertFalse(sessionUnread(current, vm.glances.value, "default"))
    }
}
