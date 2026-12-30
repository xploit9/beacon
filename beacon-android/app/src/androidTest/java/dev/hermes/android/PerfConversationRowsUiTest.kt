package dev.hermes.android

import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import dev.hermes.android.data.CHAT_APPROVAL_PATH
import dev.hermes.android.data.screenRequest
import dev.hermes.android.ui.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * Perf-e: a conversation action changes its row at the tap, before Hermes answers. Hermes' answer then confirms it;
 * a refusal puts the exact row back with today's error, and a lost answer asks Hermes before deciding.
 */
class PerfConversationRowsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(content: @Composable (BeaconViewModel) -> Unit = {}, block: (BeaconViewModel, NativeExperienceFixture) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val originKey = stringPreferencesKey("origin")
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[originKey] = "" } }
        val store = ViewModelStore()
        val fixture = NativeExperienceFixture()
        runBlocking { app.auth.persist(fixture.client.auth) }
        lateinit var vm: BeaconViewModel
        try {
            compose.runOnUiThread {
                vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java]
            }
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                app.calls.ownerScope = fixture.scope
                flow<AppState>(vm, "_ui").value = AppState(
                    origin = fixture.scope.origin, profile = fixture.scope.profile, authenticated = true,
                    owner = fixture.scope.owner, connected = true, restoringSession = false,
                    bootstrap = json("voice" to json("available" to false)),
                    sessions = fixture.sessions.keys.sorted().map { id -> fixture.snapshot(id).put("profile", fixture.scope.profile) },
                )
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Travel planning", raw = fixture.snapshot("chat-a"))
                flow<Map<String, JSONObject>>(vm, "_data").value = emptyMap()
            }
            compose.setContent { content(vm) }
            block(vm, fixture)
        } finally {
            fixture.releaseHistoryList.countDown()
            fixture.releaseReasoningOptions.countDown()
            fixture.releaseCreateAcknowledgement()
            compose.runOnUiThread { store.clear(); fixture.client.closeNative(); app.calls.ownerScope = null }
            runBlocking {
                app.preferences.edit { prior[originKey]?.let { value -> it[originKey] = value } ?: it.remove(originKey) }
                app.auth.remove(fixture.scope.origin)
            }
        }
    }

    private fun rows(vm: BeaconViewModel) = vm.ui.value.sessions
    private fun row(vm: BeaconViewModel, id: String, profile: String = "default") =
        rows(vm).firstOrNull { sessionRowId(it) == id && it.string("profile", profile) == profile }
    private fun indexOf(vm: BeaconViewModel, id: String, profile: String = "default") =
        rows(vm).indexOfFirst { sessionRowId(it) == id && it.string("profile", profile) == profile }
    private fun await(timeout: Long = 20_000, condition: () -> Boolean) = compose.waitUntil(timeout) { condition() }

    @Test(timeout = 120_000) fun aHeldRenameShowsItsNewTitleBeforeHermesAnswers() = withFixture { vm, fixture ->
        fixture.holdTitleAcknowledgement = true
        compose.runOnIdle { vm.conversationAction("chat-a", "/api/session/rename", json("title" to "Renamed at tap"), "Renamed") }
        await { row(vm, "chat-a")?.string("title") == "Renamed at tap" }
        await { fixture.requests.any { it.string("method") == "session.title" } }
        assertTrue("Hermes' answer is still held", vm.conversationPending.value.isNotEmpty())
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() }
        assertEquals("Renamed at tap", row(vm, "chat-a")?.string("title"))
    }

    @Test(timeout = 120_000) fun aRefusedRenameRestoresTheRowWhereItWasWithTheError() = withFixture { vm, fixture ->
        fixture.failNextTitle = 500 to "Synthetic refusal"
        val before = indexOf(vm, "chat-a")
        compose.runOnIdle { vm.conversationAction("chat-a", "/api/session/rename", json("title" to "Refused at tap"), "Renamed") }
        await { row(vm, "chat-a")?.string("title") == "Refused at tap" }
        await { vm.conversationPending.value.isEmpty() }
        assertEquals("Travel planning", row(vm, "chat-a")?.string("title"))
        assertEquals(before, indexOf(vm, "chat-a"))
        assertEquals("Refused at tap", vm.form.value?.values?.get("title"))
        assertTrue(vm.form.value?.error.orEmpty().contains("Couldn't rename this chat", ignoreCase = true))
        assertEquals("", vm.ui.value.error)
    }

    @Test(timeout = 120_000) fun aHeldArchiveLeavesTheListAndUnarchiveReturnsAtTheTap() = withFixture { vm, fixture ->
        fixture.holdArchiveAcknowledgement = true
        compose.runOnIdle { vm.conversationAction("chat-a", "/api/session/archive", json("archived" to true), "Archived") }
        await { row(vm, "chat-a") == null }
        assertTrue("Hermes' answer is still held", vm.conversationPending.value.isNotEmpty())
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() }
        assertNull(row(vm, "chat-a"))
        compose.runOnIdle { vm.refreshSessions(archived = true) }
        await { row(vm, "chat-a") != null }
        fixture.holdArchiveAcknowledgement = true
        compose.runOnIdle { vm.conversationAction("chat-a", "/api/session/archive", json("archived" to false), "Unarchived") }
        await { row(vm, "chat-a") == null }
        assertTrue("Hermes' answer is still held", vm.conversationPending.value.isNotEmpty())
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() }
        assertNull(row(vm, "chat-a"))
    }

    @Test(timeout = 120_000) fun aRefusedArchiveRestoresTheRowWhereItWasWithTheError() = withFixture { vm, fixture ->
        fixture.failNextArchive = 500 to "Synthetic refusal"
        val before = indexOf(vm, "chat-a")
        compose.runOnIdle { vm.conversationAction("chat-a", "/api/session/archive", json("archived" to true), "Archived") }
        await { row(vm, "chat-a") == null }
        await { vm.ui.value.error.isNotBlank() }
        assertEquals(before, indexOf(vm, "chat-a"))
        assertEquals(false, row(vm, "chat-a")?.optBoolean("archived"))
        assertTrue(vm.ui.value.error.contains("Couldn't archive or restore this chat", ignoreCase = true))
    }

    @Test(timeout = 120_000) fun aHeldDeleteLeavesTheListBeforeHermesAnswers() = withFixture { vm, fixture ->
        fixture.holdDeleteAcknowledgement = true
        compose.runOnIdle { vm.conversationAction("chat-b", "/api/session/delete", done = "Deleted") }
        await { row(vm, "chat-b") == null }
        assertTrue("Hermes' answer is still held", vm.conversationPending.value.isNotEmpty())
        fixture.releaseCreateAcknowledgement()
        await { vm.conversationPending.value.isEmpty() }
        assertNull(row(vm, "chat-b"))
    }

    @Test(timeout = 120_000) fun aDeleteWithALostAnswerChecksHermesAndKeepsTheChat() = withFixture { vm, fixture ->
        fixture.loseNextRequestOf = "session.delete"
        val before = indexOf(vm, "chat-b")
        compose.runOnIdle { vm.conversationAction("chat-b", "/api/session/delete", done = "Deleted") }
        await { row(vm, "chat-b") == null }
        await { fixture.requests.any { it.string("method") == "GET" && it.string("path") == "/api/sessions/chat-b" } }
        await { vm.ui.value.error.isNotBlank() }
        assertTrue("Hermes still has the chat", fixture.sessions.containsKey("chat-b"))
        assertNotNull("The row is back where it was", row(vm, "chat-b"))
        assertEquals(before, indexOf(vm, "chat-b"))
    }

    @Test(timeout = 120_000) fun aDeleteWithALostAnswerChecksHermesOnTheActionsOwnProfile() = withFixture { vm, fixture ->
        fixture.addProfileConversation("coder", "coder-chat", "Coder notes")
        fixture.profileSessionIds = mapOf("default" to setOf("chat-a", "chat-b"), "coder" to setOf("coder-chat"))
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").value = vm.ui.value.copy(sessions = vm.ui.value.sessions + fixture.snapshot("coder-chat").put("profile", "coder"))
        }
        fixture.loseNextRequestOf = "session.delete"
        compose.runOnIdle { vm.conversationAction("coder-chat", "/api/session/delete", done = "Deleted", profile = "coder") }
        await { row(vm, "coder-chat", "coder") == null }
        await { fixture.requests.any { it.string("method") == "GET" && it.string("path") == "/api/sessions/coder-chat" } }
        // Hermes still has the coder chat, so the lost-answer check must ask the action's own profile; the row comes back with an error.
        await { vm.ui.value.error.isNotBlank() }
        assertNotNull("The row is back where it was", row(vm, "coder-chat", "coder"))
        assertTrue("Hermes still has the chat", fixture.sessions.containsKey("coder-chat"))
        assertTrue("the check asked the coder profile", fixture.requests.any {
            it.string("method") == "GET" && it.string("path") == "/api/sessions/coder-chat" && it.string("profile") == "coder"
        })
    }

    @Test(timeout = 120_000) fun aLostAnswerForAnAppliedDeleteKeepsTheRowGone() = withFixture { vm, fixture ->
        fixture.loseNextAnswerOf = "session.delete"
        compose.runOnIdle { vm.conversationAction("chat-b", "/api/session/delete", done = "Deleted") }
        await { row(vm, "chat-b") == null }
        await { !fixture.sessions.containsKey("chat-b") }
        await { vm.conversationPending.value.isEmpty() }
        assertNull(row(vm, "chat-b"))
        assertEquals("", vm.ui.value.error)
    }

    @Test(timeout = 120_000) fun aPassiveApprovalReadShowsTheLastGoodRecordAtOnce() = withFixture { vm, fixture ->
        val owner: Scope = fixture.scope
        val request = screenRequest(CHAT_APPROVAL_PATH, mapOf("session_id" to "chat-a"))
        val saved = json("scope_key" to owner.key, "session_id" to "chat-a", "profile_mode" to "manual",
            "session_status_known" to true, "session_bypass" to false, "value" to "manual")
        runBlocking { vm.screens.open(owner) }
        vm.screens.put(owner, "picker:approvals", request, System.currentTimeMillis() - 60_000, saved)
        compose.runOnIdle {
            flow<ChatState>(vm, "_chat").value = vm.chat.value.copy(raw = vm.chat.value.raw.copy().apply { remove("runtime_session_id") })
            fixture.approvalMode = "smart"
            fixture.holdNextApprovalModeRead = true
            vm.loadChatApprovals(passive = true)
        }
        assertEquals("the saved record is the first frame", "manual", vm.data.value["picker:approvals"]?.string("profile_mode"))
        await { fixture.approvalModeReadHeld.count == 0L }
        fixture.releaseCreateAcknowledgement()
        await { vm.data.value["picker:approvals"]?.string("profile_mode") == "smart" }
    }
}
