package dev.hermes.android

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.input.TextFieldValue
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.HERMES_SETTINGS_PATH
import dev.hermes.android.data.PENDING_CHANGES_PATH
import dev.hermes.android.data.PENDING_DECISION_PATH
import org.json.JSONArray
import dev.hermes.android.ui.MoreScreen
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.SidebarNavigation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Synthetic native responses with the real Settings controls and ViewModel. */
class SettingsProfileIsolationUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<BeaconApplication>()

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(vm: BeaconViewModel, name: String) =
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    private fun field(vm: BeaconViewModel, name: String, value: Any?) {
        BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(vm, value)
    }

    private fun withFixture(block: (BeaconViewModel, NativeExperienceFixture, androidx.compose.runtime.MutableState<Boolean>, androidx.compose.runtime.MutableState<BeaconViewModel>) -> Unit) {
        check(!app.calls.state.value.active && app.calls.service == null) { "Never replace an active real call" }
        val prior = runBlocking { app.preferences.data.first() }
        runBlocking { app.preferences.edit { it[stringPreferencesKey("origin")] = "" } }
        val fixture = NativeExperienceFixture().apply { profileIsolationBots = true; notificationProfiles = listOf("default", "coder", "academic") }
        val store = ViewModelStore()
        lateinit var vm: BeaconViewModel
        runBlocking {
            // With its session cookie, as every real sign-in: without one a reconnect trusts nothing on the screen and clears it.
            app.auth.persist(fixture.client.auth.copy(cookies = listOf("__Host-hermes_session_rt=fixture-cookie; Path=/; Secure; HttpOnly")))
            fixture.client.markAuthPersisted(checkNotNull(app.auth.read(fixture.scope.origin).signInAdmission))
            fixture.notificationProfiles.forEach { profile -> app.cache.delete(fixture.scope.copy(profile = profile), "phone-editors") }
        }
        try {
            compose.runOnUiThread { vm = ViewModelProvider(store, viewModelFactory { initializer { BeaconViewModel(app, SavedStateHandle()) } })[BeaconViewModel::class.java] }
            diagnosticVm = vm; diagnosticFixture = fixture
            compose.runOnIdle {
                field(vm, "originGeneration", 100)
                field(vm, "client", fixture.client)
                field(vm, "profileSwitchClientFactoryForTest", { auth: dev.hermes.android.data.AuthContext -> fixture.freshClientFor(auth, app.auth) })
                field(vm, "sourceScope", fixture.scope.session("chat-a"))
                flow<AppState>(vm, "_ui").value = AppState(origin = fixture.scope.origin, authenticated = true, owner = fixture.scope.owner,
                    profile = "default", connected = true, restoringSession = false)
                flow<ChatState>(vm, "_chat").value = ChatState(sessionId = "chat-a", title = "Existing chat", raw = json("model" to "chat-model"))
                vm.composer(TextFieldValue("Unsent chat draft"))
                vm.storeData("picker:approvals", json("scope_key" to fixture.scope.key, "session_id" to "chat-a", "profile_mode" to "manual"))
                vm.more("Profiles")
            }
            val navigation = mutableStateOf(false)
            val rendered = mutableStateOf(vm)
            compose.setContent { NativeLocalization("en") { BeaconTheme(dark = true) { if (navigation.value) SidebarNavigation(rendered.value) else MoreScreen(rendered.value) } } }
            block(vm, fixture, navigation, rendered)
        } finally {
            compose.runOnUiThread { store.clear(); fixture.client.closeNative() }
            runBlocking {
                fixture.releaseMemoryRead.countDown()
                fixture.notificationProfiles.forEach { profile -> app.cache.delete(fixture.scope.copy(profile = profile), "phone-editors") }
                app.auth.remove(fixture.scope.origin); app.preferences.updateData { prior }
            }
        }
    }

    private var diagnosticVm: BeaconViewModel? = null
    private var diagnosticFixture: NativeExperienceFixture? = null
    private fun await(condition: () -> Boolean) = AwaitDiagnostics.await(compose, { waitState() }, condition)
    /** What a timed-out wait reports: the sign-in the app holds, the settings profile it is restoring, the memory draft and the last calls Hermes (the fixture) received. */
    private fun waitState(): String {
        val vm = diagnosticVm ?: return "no case running"
        val calls = diagnosticFixture?.requests?.toList().orEmpty().takeLast(10).joinToString { "${it.string("method")} ${it.string("path")}".trim() }
        // Who the settings editor is attached to (a client the reconnect dropped leaves it detached) and which of the restore's checks failed.
        fun peek(name: String) = BeaconViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm)
        val attached = "settingsOwner===client=${peek("settingsOwner") === vm.client} settingsClient=${peek("settingsClient")?.let(System::identityHashCode)} epoch=${peek("settingsEpoch")}/generation=${peek("originGeneration")} " +
            "authenticated=${vm.ui.value.authenticated} selecting=${vm.settingsProfileSelecting.value} restoreError='${vm.settingsProfileRestoreError.value}' restoreJobActive=${(peek("settingsRestoreJob") as? kotlinx.coroutines.Job)?.isActive}"
        return "client=${System.identityHashCode(vm.client)} connected=${vm.ui.value.connected} restoring=${vm.settingsProfileRestoring.value} settingsProfile='${vm.settingsProfile.value}' $attached " +
            "memory draft='${vm.phoneSettings.memory.value.draft.take(40)}' scope=${vm.phoneSettings.memory.value.scope} loading=${vm.phoneSettings.memory.value.loading}; notice='${vm.ui.value.notice}' error='${vm.ui.value.error}'; last calls: $calls"
    }
    private fun scrollTo(matcher: SemanticsMatcher) {
        val list = compose.onAllNodes(hasScrollToNodeAction()).fetchSemanticsNodes().maxBy { it.boundsInRoot.right }
        compose.onNode(SemanticsMatcher("Settings detail list") { it.id == list.id }).performScrollToNode(matcher)
    }
    private fun back() = compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
    private fun shell(command: String): String =
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command).use {
            java.io.FileInputStream(it.fileDescriptor).bufferedReader().readText().trim()
        }

    @Test fun openingAnotherProfilesSkillsKeepsTheChatProfileAndConversation() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.any { it.profile == "coder" } && !vm.phoneSettings.bots.value.loading }
        compose.runOnIdle { vm.phoneSettings.openBot("coder") }
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-skills"))
        compose.onNodeWithTag("profile-skills").performClick()
        await { vm.ui.value.morePage == "Skills" || vm.ui.value.profile == "coder" }

        assertEquals("default", vm.ui.value.profile)
        assertSame(fixture.client, vm.client)
        assertEquals("chat-a", vm.chat.value.sessionId)
        assertEquals("chat-model", vm.chat.value.raw.string("model"))
        assertEquals("Unsent chat draft", vm.composer.value.text)
        assertEquals("manual", vm.data.value["picker:approvals"]?.string("profile_mode"))
    }

    @Test fun openingAnotherProfilesMemoryKeepsTheSelectedSettingsProfileAndChat() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder"))
        compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-memory"))
        compose.onNodeWithTag("profile-memory").performClick()
        await { vm.ui.value.morePage == "Memory" && !vm.phoneSettings.memory.value.loading && vm.phoneSettings.memory.value.documents.isNotEmpty() }
        assertEquals("coder", vm.settingsProfile.value)
        assertEquals("coder notes", vm.phoneSettings.memory.value.documents.first { it.target == "memory" }.content)
        assertEquals("default", vm.ui.value.profile)
        assertSame(fixture.client, vm.client)
        assertEquals("chat-a", vm.chat.value.sessionId)
        assertEquals("chat-model", vm.chat.value.raw.string("model"))
        assertEquals("Unsent chat draft", vm.composer.value.text)
        val reads = fixture.requests.filter { it.string("method") == "GET" && it.string("path") == "/api/plugins/beacon/memory/documents" }
        assertEquals("coder", reads.last().string("profile"))
    }

    @Test fun twoInspectedProfilesKeepTheirSettingsAndLeaveTheChatUntouched() = withFixture { vm, fixture, navigation, _ ->
        val assistantProfile = vm.preferences.value.assistantProfile
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        for ((profile, approval) in listOf("coder" to "manual", "academic" to "smart")) {
            scrollTo(hasTestTag("profile-open:$profile"))
            compose.onNodeWithTag("profile-open:$profile").performClick()
            await { vm.phoneSettings.bots.value.selected?.profile == profile && !vm.phoneSettings.bots.value.loading }
            assertEquals("$profile-model", vm.phoneSettings.bots.value.selected?.model)
            await { vm.data.value["profile:approvals"]?.string("scope_key") == fixture.scope.copy(profile = profile).key }
            scrollTo(hasTestTag("profile-approvals"))
            // A pane too narrow for both words shows the choice as a menu.
            if (compose.onAllNodesWithTag("profile-approval-$approval").fetchSemanticsNodes().isEmpty())
                compose.onNode(hasText("Hermes commands") and hasClickAction()).performClick()
            compose.onNodeWithTag("profile-approval-$approval").performClick()
            await { fixture.isolationApprovals[profile] == approval }
            compose.runOnIdle { vm.phoneSettings.editBot(true); vm.phoneSettings.botDraft("fixture", "$profile-updated"); vm.phoneSettings.saveBot() }
            await { fixture.isolationModels[profile] == "$profile-updated" && !vm.phoneSettings.bots.value.saving }

            scrollTo(hasTestTag("profile-skills"))
            compose.onNodeWithTag("profile-skills").performClick()
            await { vm.ui.value.morePage == "Skills" && vm.phoneSettings.skills.value.skills.isNotEmpty() && !vm.phoneSettings.skills.value.loading }
            val skill = vm.phoneSettings.skills.value.skills.single()
            compose.runOnIdle { vm.phoneSettings.openSkill(skill) }
            await { vm.phoneSettings.skills.value.content != null && !vm.phoneSettings.skills.value.loading }
            assertEquals("${profile.replaceFirstChar(Char::uppercase)} instructions", vm.phoneSettings.skills.value.content?.content)
            compose.runOnIdle { vm.phoneSettings.skillEdit(true); vm.phoneSettings.skillDraft("$profile saved skill"); vm.phoneSettings.saveSkill() }
            await { fixture.isolationSkills[profile] == "$profile saved skill" && !vm.phoneSettings.skills.value.saving }
            back(); await { vm.phoneSettings.skills.value.selected == null }
            back(); await { vm.ui.value.morePage == "Profiles" && vm.phoneSettings.bots.value.selected?.profile == profile && !vm.phoneSettings.bots.value.loading }

            scrollTo(hasTestTag("profile-memory"))
            compose.onNodeWithTag("profile-memory").performClick()
            await { vm.ui.value.morePage == "Memory" && vm.phoneSettings.memory.value.documents.isNotEmpty() && !vm.phoneSettings.memory.value.loading }
            assertEquals("$profile notes", vm.phoneSettings.memory.value.documents.first { it.target == "memory" }.content)
            compose.runOnIdle { vm.phoneSettings.editMemory("memory"); vm.phoneSettings.memoryDraft("$profile saved notes"); vm.phoneSettings.saveMemory() }
            await { fixture.isolationMemory.getValue(profile)["memory"] == "$profile saved notes" && !vm.phoneSettings.memory.value.saving }
            back(); await { vm.ui.value.morePage == "Profiles" && vm.phoneSettings.bots.value.selected?.profile == profile && !vm.phoneSettings.bots.value.loading }
            back(); await { vm.phoneSettings.bots.value.selected == null && !vm.settingsProfileSelecting.value }
        }
        assertEquals("default", vm.ui.value.profile)
        assertSame(fixture.client, vm.client)
        assertEquals("chat-a", vm.chat.value.sessionId)
        assertEquals("chat-model", vm.chat.value.raw.string("model"))
        assertEquals("Unsent chat draft", vm.composer.value.text)
        assertEquals("manual", vm.data.value["picker:approvals"]?.string("profile_mode"))
        assertEquals(assistantProfile, vm.preferences.value.assistantProfile)
        assertEquals("default", runBlocking { app.auth.read(fixture.scope.origin).profile })
        assertEquals(setOf("coder", "academic"), fixture.requests.filter { it.string("method") == "PUT" && Regex("/api/profiles/[a-z0-9][a-z0-9_-]*/model").matches(it.string("path")) }.map { it.string("profile") }.toSet())
        for (path in listOf("/api/plugins/beacon/mobile/skills/content", "/api/plugins/beacon/memory/documents")) {
            assertEquals(setOf("coder", "academic"), fixture.requests.filter { it.string("method") == "PUT" && it.string("path") == path }.map { it.string("profile") }.toSet())
        }
        assertEquals(setOf("coder", "academic"), fixture.requests.filter { it.string("method") == "config.set" && it.optJSONObject("params")?.string("key") == "approvals.mode" }.map { it.getJSONObject("params").string("profile") }.toSet())

        back(); await { vm.ui.value.tab == "Chat" }
        compose.runOnIdle { navigation.value = true }
        compose.onNodeWithTag("navigation-profile").performClick()
        await { compose.onAllNodes(hasText("Coder") and hasAnyAncestor(isPopup())).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(hasText("Coder") and hasAnyAncestor(isPopup())).performClick()
        await { vm.ui.value.profile == "coder" }
        assertTrue(vm.client?.scope?.profile == "coder")
    }

    @Test fun lateMemoryForPreviousProfileDoesNotReplaceTheCurrentProfile() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        fixture.holdMemoryProfile = "coder"
        scrollTo(hasTestTag("profile-memory")); compose.onNodeWithTag("profile-memory").performClick()
        await { fixture.memoryReadCaptured.count == 0L }
        back(); await { vm.ui.value.morePage == "Profiles" && vm.phoneSettings.bots.value.selected?.profile == "coder" }
        back(); await { vm.phoneSettings.bots.value.selected == null && !vm.settingsProfileSelecting.value }
        scrollTo(hasTestTag("profile-open:academic")); compose.onNodeWithTag("profile-open:academic").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "academic" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-memory")); compose.onNodeWithTag("profile-memory").performClick()
        await { vm.phoneSettings.memory.value.documents.any { it.content == "academic notes" } && !vm.phoneSettings.memory.value.loading }
        fixture.releaseMemoryRead.countDown()
        await { fixture.memoryReadReturned.count == 0L }
        compose.waitForIdle()
        assertEquals(fixture.scope.copy(profile = "academic").key, vm.phoneSettings.memory.value.scope)
        assertEquals("academic notes", vm.phoneSettings.memory.value.documents.first { it.target == "memory" }.content)
        assertEquals("default", vm.ui.value.profile)
        assertEquals("chat-a", vm.chat.value.sessionId)
    }

    @Test fun deletedOrUnauthorizedProfileCannotBeEdited() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        fixture.notificationProfiles = listOf("default", "academic")
        compose.runOnIdle { vm.clearMessage() }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.ui.value.notice.isNotBlank() && !vm.settingsProfileSelecting.value }
        assertEquals(null, vm.phoneSettings.bots.value.selected)
        assertEquals("default", vm.ui.value.profile)
        fixture.notificationProfiles = listOf("default", "coder", "academic")
        fixture.rejectedProfiles += "coder"
        compose.runOnIdle { vm.clearMessage() }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { !vm.phoneSettings.bots.value.loading && vm.phoneSettings.bots.value.error.isNotBlank() }
        assertEquals(null, vm.phoneSettings.bots.value.selected)
        assertTrue(fixture.requests.none { it.string("method") == "PUT" && it.string("profile") == "coder" })
        assertEquals("chat-a", vm.chat.value.sessionId)
    }

    @Test fun olderServerWithoutProfileCatalogStillOpensTheActiveProfilesMemory() = withFixture { vm, fixture, _, _ ->
        fixture.profileCatalogUnavailable = true
        compose.runOnIdle { vm.more("Memory") }
        await { vm.phoneSettings.memory.value.documents.any { it.content == "default notes" } && !vm.phoneSettings.memory.value.loading }
        assertEquals("default", vm.ui.value.profile)
        assertEquals("chat-a", vm.chat.value.sessionId)
        assertTrue(fixture.requests.any { it.string("path") == "/api/plugins/beacon/memory/documents" && it.string("profile") == "default" })
    }

    @Test fun cancellingAnEditAndBackPreserveTheInspectedProfileAndChat() = withFixture { vm, _, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-memory")); compose.onNodeWithTag("profile-memory").performClick()
        await { vm.phoneSettings.memory.value.documents.any { it.content == "coder notes" } && !vm.phoneSettings.memory.value.loading }
        compose.runOnIdle { vm.phoneSettings.editMemory("memory"); vm.phoneSettings.memoryDraft("recoverable coder draft") }
        back(); compose.onNodeWithText("Keep editing").performClick()
        assertEquals("recoverable coder draft", vm.phoneSettings.memory.value.draft)
        back(); compose.onNodeWithText("Discard changes").performClick()
        await { vm.phoneSettings.memory.value.editing.isBlank() }
        back(); await { vm.ui.value.morePage == "Profiles" && vm.phoneSettings.bots.value.selected?.profile == "coder" }
        assertEquals("default", vm.ui.value.profile)
        assertEquals("chat-a", vm.chat.value.sessionId)
        assertEquals("Unsent chat draft", vm.composer.value.text)
    }

    @Test fun anActiveMemoryEditFollowsPredictiveBackAndDiscardsOnlyAfterConfirmation() {
        val prior = shell("settings get global animator_duration_scale")
        shell("settings put global animator_duration_scale 1")
        try {
            withFixture { vm, _, _, _ ->
                await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
                scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
                await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
                scrollTo(hasTestTag("profile-memory")); compose.onNodeWithTag("profile-memory").performClick()
                await { vm.ui.value.morePage == "Memory" && vm.phoneSettings.memory.value.documents.any { it.content == "coder notes" } && !vm.phoneSettings.memory.value.loading }
                compose.runOnIdle { vm.phoneSettings.editMemory("memory"); vm.phoneSettings.memoryDraft("coder notes, edited") }
                compose.waitUntil(5_000) { compose.onAllNodesWithTag("memory-page").fetchSemanticsNodes().isNotEmpty() }
                compose.waitForIdle()
                val dispatcher = compose.activity.onBackPressedDispatcher
                val before = compose.onNodeWithTag("memory-page").getUnclippedBoundsInRoot()
                fun event(progress: Float) = BackEventCompat(0f, 400f, progress, BackEventCompat.EDGE_LEFT)
                compose.runOnIdle { dispatcher.dispatchOnBackStarted(event(0f)) }
                compose.waitForIdle()
                compose.runOnIdle { dispatcher.dispatchOnBackProgressed(event(0.5f)) }
                compose.waitForIdle()
                val swiping = compose.onNodeWithTag("memory-page").getUnclippedBoundsInRoot()
                assertTrue("the editing page follows the swipe", swiping.left.value - before.left.value > 100f)
                assertEquals("a swipe in progress keeps the draft", "memory", vm.phoneSettings.memory.value.editing)
                compose.runOnIdle { dispatcher.dispatchOnBackCancelled() }
                compose.waitUntil(5_000) { kotlin.math.abs((compose.onNodeWithTag("memory-page").getUnclippedBoundsInRoot().left - before.left).value) < 1f }
                assertEquals("cancel keeps the draft", "memory", vm.phoneSettings.memory.value.editing)
                compose.runOnIdle { dispatcher.dispatchOnBackStarted(event(0f)) }
                compose.waitForIdle()
                compose.runOnIdle { dispatcher.dispatchOnBackProgressed(event(0.5f)) }
                compose.waitForIdle()
                compose.runOnIdle { dispatcher.onBackPressed() }
                compose.waitUntil(5_000) { compose.onAllNodesWithText("Discard unsaved changes?").fetchSemanticsNodes().isNotEmpty() }
                assertEquals("the draft is not dropped before confirmation", "memory", vm.phoneSettings.memory.value.editing)
                compose.onNodeWithText("Discard changes").performClick()
                await { vm.phoneSettings.memory.value.editing.isBlank() }
            }
        } finally {
            shell(if (prior.isNullOrBlank() || prior == "null") "settings delete global animator_duration_scale" else "settings put global animator_duration_scale $prior")
        }
    }

    @Test fun signOutRetainsTheInspectedProfilesDraftAndClearsItsAuthority() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-memory")); compose.onNodeWithTag("profile-memory").performClick()
        await { vm.phoneSettings.memory.value.documents.any { it.content == "coder notes" } && !vm.phoneSettings.memory.value.loading }
        compose.runOnIdle { vm.phoneSettings.editMemory("memory"); vm.phoneSettings.memoryDraft("draft before sign-out"); vm.logout() }
        await { !vm.ui.value.authenticated && vm.client == null }
        val saved = org.json.JSONObject(requireNotNull(runBlocking { app.cache.read(fixture.scope.copy(profile = "coder"), "phone-editors") }))
        assertEquals(fixture.scope.copy(profile = "coder").key, saved.getString("scope"))
        assertEquals("coder notes", saved.getJSONObject("memory").getString("base"))
        assertEquals("draft before sign-out", saved.getJSONObject("memory").getString("draft"))
        assertEquals("", vm.settingsProfile.value)
    }

    @Test fun recreationReauthorizesTheInspectedProfileAndRestoresItsDraft() = withFixture { vm, fixture, _, rendered ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-memory")); compose.onNodeWithTag("profile-memory").performClick()
        await { vm.phoneSettings.memory.value.documents.any { it.content == "coder notes" } && !vm.phoneSettings.memory.value.loading }
        compose.runOnIdle { vm.phoneSettings.editMemory("memory"); vm.phoneSettings.memoryDraft("recreated coder draft") }
        val coder = fixture.scope.copy(profile = "coder")
        await { runBlocking { app.cache.read(coder, "phone-editors") } != null }
        val original = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
        val restoredHandle = SavedStateHandle(original.keys().associateWith { original.get<Any?>(it) })
        val recreatedStore = ViewModelStore()
        try {
            lateinit var recreated: BeaconViewModel
            compose.runOnUiThread { recreated = ViewModelProvider(recreatedStore, viewModelFactory { initializer { BeaconViewModel(app, restoredHandle) } })[BeaconViewModel::class.java] }
            compose.runOnIdle {
                field(recreated, "originGeneration", 100); field(recreated, "client", fixture.client)
                field(recreated, "sourceScope", fixture.scope.session("chat-a"))
                flow<AppState>(recreated, "_ui").value = vm.ui.value.copy(tab = "More", morePage = "Memory")
                flow<ChatState>(recreated, "_chat").value = vm.chat.value
                rendered.value = recreated
            }
            await { !recreated.settingsProfileRestoring.value && recreated.settingsProfile.value == "coder" && recreated.phoneSettings.memory.value.draft == "recreated coder draft" }
            assertEquals("coder notes", recreated.phoneSettings.memory.value.documents.single().content)
            assertEquals("a".repeat(64), recreated.phoneSettings.memory.value.documents.single().revision)
            assertEquals("default", recreated.ui.value.profile)
            assertEquals("chat-a", recreated.chat.value.sessionId)
            back(); compose.onNodeWithText("Keep editing").performClick()
            assertEquals("recreated coder draft", recreated.phoneSettings.memory.value.draft)
        } finally { compose.runOnUiThread { recreatedStore.clear() } }
    }

    @Test fun reconnectReauthorizesTheInspectedProfileAndKeepsItsDraft() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-memory")); compose.onNodeWithTag("profile-memory").performClick()
        await { vm.phoneSettings.memory.value.documents.any { it.content == "coder notes" } && !vm.phoneSettings.memory.value.loading }
        val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
        val originalClient = vm.client
        compose.runOnIdle {
            saved["session:${fixture.scope.key}"] = "chat-a"
            vm.phoneSettings.editMemory("memory"); vm.phoneSettings.memoryDraft("draft across reconnect")
            vm.connect(fixture.scope.origin)
        }
        await { vm.client != null && vm.client !== originalClient && vm.ui.value.connected && !vm.settingsProfileRestoring.value && vm.settingsProfile.value == "coder" && vm.phoneSettings.memory.value.draft == "draft across reconnect" }
        assertEquals("default", vm.ui.value.profile)
        assertEquals(fixture.scope.copy(profile = "coder").key, vm.phoneSettings.memory.value.scope)
        assertEquals("coder notes", vm.phoneSettings.memory.value.documents.first { it.target == "memory" }.content)
    }

    /**
     * The page asks to restore the moment a reconnect marks it restoring, while the old sign-in still reads connected; a cache that is busy keeps the reconnect in that
     * gap, so the restore can start against the client the reconnect is about to drop. The draft must survive and the page must leave its restoring state.
     */
    @Test fun reconnectKeepsTheInspectedProfileDraftWhileTheCacheIsBusy() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-memory")); compose.onNodeWithTag("profile-memory").performClick()
        await { vm.phoneSettings.memory.value.documents.any { it.content == "coder notes" } && !vm.phoneSettings.memory.value.loading }
        val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
        val originalClient = vm.client
        val cacheLock = app.cache.javaClass.getDeclaredField("lock").apply { isAccessible = true }.get(app.cache) as Mutex
        // The cache is busy from the moment the reconnect marks the page restoring (taken in the setter's own call, before the reconnect's first cache write), for a while.
        val busy = CoroutineScope(Dispatchers.Unconfined).launch {
            vm.settingsProfileRestoring.first { it }
            cacheLock.lock()
            try { delay(1_500) } finally { cacheLock.unlock() }
        }
        try {
            compose.runOnIdle {
                saved["session:${fixture.scope.key}"] = "chat-a"
                vm.phoneSettings.editMemory("memory"); vm.phoneSettings.memoryDraft("draft across reconnect")
                vm.connect(fixture.scope.origin)
            }
            await { vm.client != null && vm.client !== originalClient && vm.ui.value.connected && !vm.settingsProfileRestoring.value && vm.settingsProfile.value == "coder" && vm.phoneSettings.memory.value.draft == "draft across reconnect" }
            assertEquals("default", vm.ui.value.profile)
            assertEquals(fixture.scope.copy(profile = "coder").key, vm.phoneSettings.memory.value.scope)
            assertEquals("coder notes", vm.phoneSettings.memory.value.documents.first { it.target == "memory" }.content)
        } finally { busy.cancel() }
    }

    /** The page can open again on the old connection just before the reconnect drops it: it must open once more on the new one, with the draft. */
    @Test(timeout = 120_000) fun reconnectOpensTheInspectedProfileAgainWhenItHadOpenedOnTheOldConnection() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-memory")); compose.onNodeWithTag("profile-memory").performClick()
        await { vm.phoneSettings.memory.value.documents.any { it.content == "coder notes" } && !vm.phoneSettings.memory.value.loading }
        val saved = BeaconViewModel::class.java.getDeclaredField("saved").apply { isAccessible = true }.get(vm) as SavedStateHandle
        val originalClient = vm.client
        fun open() = !vm.settingsProfileRestoring.value && vm.settingsProfile.value == "coder"
        val held = java.util.concurrent.atomic.AtomicBoolean()
        // The reconnect waits after its own read of the saved sign-in, not inside it: the store monitor that read holds is the one the page's own request and its
        // restore wait for, so held there the page never opens. Past it, the page opens on the old connection, and the reconnect must open it again on the new one.
        vm.afterSignInReadForTest = {
            withContext(Dispatchers.IO) {
                val end = System.nanoTime() + 10_000_000_000L
                while (!open() && System.nanoTime() < end) Thread.sleep(5)
            }
            if (open() && vm.client === originalClient) held.set(true)
        }
        try {
            compose.runOnIdle {
                saved["session:${fixture.scope.key}"] = "chat-a"
                vm.phoneSettings.editMemory("memory"); vm.phoneSettings.memoryDraft("draft across reconnect")
                vm.connect(fixture.scope.origin)
            }
            await { vm.client != null && vm.client !== originalClient && vm.ui.value.connected }
            assertTrue("the page had opened on the old connection", held.get())
            await { open() && vm.phoneSettings.memory.value.draft == "draft across reconnect" }
            assertEquals(fixture.scope.copy(profile = "coder").key, vm.phoneSettings.memory.value.scope)
        } finally { vm.afterSignInReadForTest = null }
    }

    @Suppress("UNCHECKED_CAST")
    private fun botRoster(vm: BeaconViewModel) = dev.hermes.android.data.NativeBotModeController::class.java.getDeclaredField("mutable").apply { isAccessible = true }
        .get(vm.botMode) as MutableStateFlow<dev.hermes.android.data.NativeBotModeState>

    @Test fun theBotModeMemoryTileOpensTheOpenBotsMemoryAndNamesItWithItsAvatar() = withFixture { vm, fixture, navigation, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        val coder = dev.hermes.android.data.BotModeBot("coder", "Coder", "Reviews code")
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").let { ui -> ui.value = ui.value.copy(botModeEnabled = true, tab = "More", morePage = "Bots") }
            botRoster(vm).value = dev.hermes.android.data.NativeBotModeState(bots = listOf(dev.hermes.android.data.BotModeBot("default", "Default", ""), coder), activeBot = coder, loaded = true)
            navigation.value = true
        }
        compose.onNodeWithTag("navigation-memory").assertIsDisplayed().performClick()
        // The fixture draws either the drawer or the Memory page, so the page loads only once the drawer is gone: first the switch to the bot, then the page.
        await { vm.ui.value.morePage == "Memory" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value }
        compose.runOnIdle { navigation.value = false }
        await { vm.phoneSettings.memory.value.documents.isNotEmpty() && !vm.phoneSettings.memory.value.loading }
        // The page is the open bot's memory, not the chats' profile, and it says whose it is: avatar and name, never the word Profile.
        assertEquals("coder notes", vm.phoneSettings.memory.value.documents.first { it.target == "memory" }.content)
        assertEquals("default", vm.ui.value.profile)
        compose.onNodeWithTag("bot-page-avatar").assertIsDisplayed()
        compose.onAllNodesWithText("Coder").fetchSemanticsNodes().let { assertTrue("The bot's name is in the page header", it.isNotEmpty()) }
        compose.onAllNodesWithText("Profile · ", substring = true).assertCountEquals(0)
        assertTrue("Memory was read for the bot", fixture.requests.filter { it.string("path") == "/api/plugins/beacon/memory/documents" }.any { it.string("profile") == "coder" })
        // A picture of the page for the review, only in the explicit synthetic probe run.
        if (androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("native_ui_probe") == "1") {
            val automation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().uiAutomation
            automation.waitForIdle(400, 4000)
            val bitmap = requireNotNull(automation.takeScreenshot())
            val dir = java.io.File(requireNotNull(app.getExternalFilesDir(null)), "botmode-shots").apply { mkdirs() }
            java.io.File(dir, "memory-page-bot-coder.png").outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            bitmap.recycle()
        }
    }

    @Test fun theBotModeMemoryTileOpensTheMainBotsMemoryWhenNoBotChatIsOpen() = withFixture { vm, _, navigation, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        compose.runOnIdle {
            flow<AppState>(vm, "_ui").let { ui -> ui.value = ui.value.copy(botModeEnabled = true, tab = "More", morePage = "Bots") }
            botRoster(vm).value = dev.hermes.android.data.NativeBotModeState(bots = listOf(dev.hermes.android.data.BotModeBot("default", "Default", "")), loaded = true)
            navigation.value = true
        }
        compose.onNodeWithTag("navigation-memory").assertIsDisplayed().performClick()
        await { vm.ui.value.morePage == "Memory" && vm.settingsProfile.value == "default" && !vm.settingsProfileSelecting.value }
        compose.runOnIdle { navigation.value = false }
        await { vm.phoneSettings.memory.value.documents.isNotEmpty() && !vm.phoneSettings.memory.value.loading }
        compose.onNodeWithTag("bot-page-avatar").assertIsDisplayed()
        compose.onAllNodesWithText("Profile · ", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText(vm.preferences.value.assistantName).fetchSemanticsNodes().let { assertTrue("The main bot's name is in the page header", it.isNotEmpty()) }
    }

    @Test fun theSettingsHubDropsTheInspectedProfileBeforeProvidersAndModels() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value }
        // The drawer's Settings tile returns to the hub; the inspected profile does not follow it.
        compose.runOnIdle { vm.navigate("Settings") }
        await { vm.ui.value.tab == "More" && vm.ui.value.morePage.isBlank() && vm.settingsProfile.value.isBlank() && vm.phoneSettings.bots.value.selected == null }
        compose.runOnIdle { vm.more("Providers & models") }
        await { vm.ui.value.morePage == "Providers & models" && vm.settingsProfile.value.isBlank() && !vm.settingsProfileSelecting.value }
        await { fixture.requests.any { it.string("method") == "GET" && it.string("path") == "/api/model/options" && it.string("profile") == "default" } }
        assertEquals("default", vm.settingsProfileClient()?.scope?.profile)
    }

    /** Search and chat commands open one setting of the active profile: Back leaves it, and the Profiles row then opens on its list. */
    @Test fun backFromASettingOpenedBySearchLeavesItAndProfilesOpensOnItsList() = withFixture { vm, _, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        for (setting in listOf("personality", "approvals")) {
            compose.runOnIdle { vm.navigate("Settings") }
            await { vm.ui.value.tab == "More" && vm.ui.value.morePage.isBlank() }
            compose.runOnIdle { vm.more("profile-setting:$setting") }
            await { vm.phoneSettings.bots.value.selected?.profile == "default" && !vm.phoneSettings.bots.value.loading && !vm.settingsProfileSelecting.value }
            compose.waitForIdle()
            androidx.test.espresso.Espresso.pressBack()
            compose.waitForIdle()
            compose.waitUntil("Back leaves $setting", 5_000) { compose.onAllNodesWithTag("settings-search").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(setting, "", vm.ui.value.morePage)
            compose.runOnIdle { vm.more("Profiles") }
            compose.waitUntil("Profiles opens on its list after $setting", 5_000) { compose.onAllNodesWithTag("profile-open:coder").fetchSemanticsNodes().isNotEmpty() }
        }
    }

    /** A provider's own page is one step below the list it was opened from, by the header arrow and by the phone's Back. */
    @Test fun aProviderOpensItsOwnPageAndBackReturnsOneStep() = withFixture { vm, fixture, _, _ ->
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:fixture").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider-model:synthetic-model").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("add-provider-replace-key").assertCountEquals(0)
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider:openai").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("add-provider:openai").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider-key").fetchSemanticsNodes().isNotEmpty() }
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider:openai").fetchSemanticsNodes().isNotEmpty() }
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("provider:fixture").fetchSemanticsNodes().isNotEmpty() }
        scrollTo(hasTestTag("provider:fixture")); compose.onNodeWithTag("provider:fixture").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider-model:synthetic-model").fetchSemanticsNodes().isNotEmpty() }
        androidx.test.espresso.Espresso.pressBack()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("providers-page").fetchSemanticsNodes().isNotEmpty() }
    }

    /** The app's own reconnect, waited to its end. */
    private fun reconnect(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        val before = vm.client
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        await { vm.client != null && vm.client !== before && vm.ui.value.connected && !vm.ui.value.loading }
        compose.waitForIdle()
    }

    @Test fun aSignInCodeBeingTypedStaysThroughAReconnect() = withFixture { vm, fixture, _, _ ->
        fixture.providerOAuthFlow = "pkce"; fixture.providerOAuthWaiting = true
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:oauth-test").performScrollTo().performClick()
        compose.onNodeWithText("Sign in").performScrollTo().performClick()
        await { compose.onAllNodesWithText("Sign-in code").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Sign-in code").performScrollTo().performTextInput("synthetic-code")
        reconnect(vm, fixture)
        // The field is masked; Submit is enabled only while it holds a code.
        compose.onNodeWithText("Submit").performScrollTo().assertIsEnabled()
    }

    @Test fun anOpenFormKeepsItsWordsThroughAReconnect() = withFixture { vm, fixture, _, _ ->
        compose.runOnIdle {
            vm.openForm(dev.hermes.android.ui.ActionForm("Chat name", "/api/session/rename",
                listOf(dev.hermes.android.ui.Field("title", "Chat name")), json("session_id" to "chat-a")))
            vm.formValue("title", "Half typed")
        }
        reconnect(vm, fixture)
        // The chat is bound again too: that was the second place that closed the form.
        await { vm.chat.value.projectionReady }
        assertEquals("Half typed", vm.form.value?.values?.get("title"))
    }

    private fun noteForm(title: String) = dev.hermes.android.ui.ActionForm(title, "",
        listOf(dev.hermes.android.ui.Field("text", "Text", dev.hermes.android.ui.FieldType.MULTILINE)))
    private fun draftRow(scope: dev.hermes.android.core.Scope, form: dev.hermes.android.ui.ActionForm) =
        runBlocking { app.cache.read(scope, dev.hermes.android.ui.formDraftKey(form)) }

    @Test fun aFormNothingClosedOpensAgainWithItsWordsAndOneHeClosedOpensEmpty() = withFixture { vm, fixture, _, _ ->
        compose.runOnIdle { vm.openForm(noteForm("Note")); vm.formValue("text", "Half typed") }
        await { draftRow(fixture.scope, noteForm("Note")) != null }
        // As Android ending Beacon leaves it: another form stands where this one did, and nothing closed it.
        compose.runOnIdle { vm.openForm(noteForm("Other")); vm.openForm(noteForm("Note")) }
        await { vm.form.value?.values?.get("text") == "Half typed" }
        compose.runOnIdle { vm.dismissForm() }
        await { draftRow(fixture.scope, noteForm("Note")) == null }
        compose.runOnIdle { vm.openForm(noteForm("Note")) }
        compose.waitForIdle()
        assertEquals("", vm.form.value?.values?.get("text"))
    }

    @Test fun wordsTypedWithNoConnectionAreKeptAndAFormClosedThenStaysClosed() = withFixture { vm, fixture, _, _ ->
        compose.runOnIdle {
            // What a start without a network leaves: the account is known, and there is no client.
            field(vm, "cachedOwnerScope", fixture.scope); field(vm, "client", null)
            vm.openForm(noteForm("Note")); vm.formValue("text", "Half typed")
        }
        await { draftRow(fixture.scope, noteForm("Note")) != null }
        compose.runOnIdle { vm.dismissForm() }
        await { draftRow(fixture.scope, noteForm("Note")) == null }
    }

    @Test fun aPrivateChatsRenameIsNeverWrittenDown() = withFixture { vm, fixture, _, _ ->
        fun rename(chat: String) = dev.hermes.android.ui.ActionForm("Rename", "/api/session/rename",
            listOf(dev.hermes.android.ui.Field("title", "Chat name")), json("session_id" to chat))
        // An id of its own: the phone's mark of a private chat cannot be taken back.
        val secret = "private-form-" + java.util.UUID.randomUUID()
        assertTrue(runBlocking { app.privateChats.mark(fixture.scope.session(secret)) })
        compose.runOnIdle { vm.openForm(rename(secret)); vm.formValue("title", "Secret") }
        // Longer than the wait before a write.
        Thread.sleep(1_000)
        assertEquals("nothing under the profile", null, draftRow(fixture.scope, rename(secret)))
        assertEquals("nothing under the chat", null, draftRow(fixture.scope.session(secret), rename(secret)))
        compose.runOnIdle { vm.openForm(rename("chat-b")); vm.formValue("title", "Kept") }
        await { draftRow(fixture.scope.session("chat-b"), rename("chat-b")) != null }
    }

    @Test fun twoTemplateCardsKeepTheirOwnWords() = withFixture { vm, _, _, _ ->
        fun key(card: String) = compose.runOnIdle {
            dev.hermes.android.ui.cronForm(vm, null, emptyList(), "UTC", {}, format = dev.hermes.android.tasks.ScheduleFormat(locale = java.util.Locale.US), start = dev.hermes.android.tasks.BlueprintCard(card, card, "", null))
            dev.hermes.android.ui.formDraftKey(checkNotNull(vm.form.value))
        }
        assertTrue(key("brief") != key("review"))
    }

    @Test fun aSaveCutOffByAReconnectSaysItWasNotConfirmedAndKeepsTheWords() = withFixture { vm, fixture, _, _ ->
        val path = "/api/plugins/beacon/mobile/files/create"
        fun sent() = fixture.requests.count { it.string("path") == path }
        fixture.loseAnswerFor = path
        compose.runOnIdle {
            vm.openForm(dev.hermes.android.ui.ActionForm("Create file", "/api/pc/file/create",
                listOf(dev.hermes.android.ui.Field("content", "Initial content")), json("path" to "/synthetic/note.txt")))
            vm.formValue("content", "Half typed"); vm.submitForm()
        }
        await { sent() == 1 }
        reconnect(vm, fixture)
        fixture.answerLost.countDown()
        await { vm.form.value?.error == "Hermes didn't confirm. Refresh to check." }
        assertEquals("Half typed", vm.form.value?.values?.get("content"))
        assertEquals(1, sent())
    }

    @Test fun aKeySaveThatFailsAfterHeLeftSaysNothingThere() = withFixture { vm, fixture, _, _ ->
        startAddingProvider(vm, fixture)
        fixture.loseAnswerFor = "/api/providers/validate"
        compose.onNodeWithTag("add-provider:openai").performScrollTo().performClick()
        compose.onNodeWithTag("add-provider-key").performScrollTo().performTextInput("synthetic-key")
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        await { fixture.requests.any { it.string("path") == "/api/providers/validate" } }
        back()
        fixture.answerLost.countDown()
        // Another provider's page: its Sign in is enabled only once the save has ended.
        compose.onNodeWithTag("add-provider:oauth-test").performScrollTo().performClick()
        await { compose.onAllNodes(hasText("Sign in") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithText("Couldn't save").assertCountEquals(0)
    }

    /** 275: the copy pasted into a provider's key page comes off the clipboard once Hermes has the key. */
    @Test fun aPastedKeyComesOffTheClipboardOnceHermesHasIt() = withFixture { vm, fixture, _, _ ->
        pasteAKey(vm, fixture, "synthetic-275-key")
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        await { savedEnvKey(fixture) }
        await { !clipboard.hasPrimaryClip() }
    }

    /** 275: a copy another app made after the paste is not the app's to clear, so it stays. */
    @Test fun aCopyMadeAfterThePasteStaysWhenTheKeyIsSaved() = withFixture { vm, fixture, _, _ ->
        pasteAKey(vm, fixture, "synthetic-275-key")
        holdClip("synthetic-275-later-copy", "synthetic-275-later")
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        await { savedEnvKey(fixture) }
        assertEquals("synthetic-275-later-copy", clipText())
    }

    /** 275: a refused key is the owner's to correct, so it stays on the clipboard and is not saved. */
    @Test fun aRefusedKeyStaysOnTheClipboardForTheCorrection() = withFixture { vm, fixture, _, _ ->
        fixture.providerKeyRefused = true
        pasteAKey(vm, fixture, "synthetic-275-key")
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        await { compose.onAllNodesWithText("Key rejected").fetchSemanticsNodes().isNotEmpty() }
        assertEquals("synthetic-275-key", clipText())
        assertTrue("A refused key is not saved", fixture.requests.none { it.string("path") == "/api/env" && it.string("method") == "PUT" })
    }

    /** 275: a provider Hermes could not reach to ask still gets the key, so the pasted copy still goes. */
    @Test fun aKeyHermesCouldNotTestComesOffTheClipboardToo() = withFixture { vm, fixture, _, _ ->
        fixture.providerKeyUnreachable = true
        pasteAKey(vm, fixture, "synthetic-275-key")
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        await { savedEnvKey(fixture) }
        await { !clipboard.hasPrimaryClip() }
    }

    @Test fun anEndedSignInClosesTheOpenFormAndThePasteBox() = withFixture { vm, fixture, _, _ ->
        compose.runOnIdle { vm.more("MCP servers") }
        await { compose.onAllNodes(hasTestTag("mcp-add") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("mcp-add").performClick()
        compose.onNodeWithTag("mcp-paste-input").performTextInput("https://mcp.example.com")
        compose.runOnIdle {
            vm.openForm(dev.hermes.android.ui.ActionForm("Chat name", "/api/session/rename",
                listOf(dev.hermes.android.ui.Field("title", "Chat name")), json("session_id" to "chat-a")))
            BeaconViewModel::class.java.getDeclaredMethod("fail", Throwable::class.java).apply { isAccessible = true }
                .invoke(vm, dev.hermes.android.data.NativeAuthExpiredException())
        }
        await { compose.onAllNodesWithTag("mcp-paste-input").fetchSemanticsNodes().isEmpty() }
        assertEquals(null, vm.form.value)
    }

    @Test fun hisOwnProfilesPageStandsThroughAReconnectAndBackHolds() = withFixture { vm, fixture, _, _ ->
        compose.runOnIdle { vm.openSettingsProfileTool("default", "MCP servers") }
        await { vm.ui.value.morePage == "MCP servers" && compose.onAllNodes(hasTestTag("mcp-add") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        fixture.holdNextBootstrap.set(true)
        compose.runOnIdle { vm.connect(fixture.scope.origin) }
        assertTrue(fixture.bootstrapHeld.await(10, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(false, vm.settingsProfileRestoring.value)
        back()
        fixture.releaseBootstrap.countDown()
        await { vm.client != null && vm.ui.value.connected && !vm.ui.value.loading }
        compose.waitForIdle()
        assertEquals(null, vm.phoneSettings.bots.value.selected)
        assertTrue(vm.ui.value.morePage != "MCP servers")
    }

    @Test fun aServerBeingPastedStaysThroughAReconnect() = withFixture { vm, fixture, _, _ ->
        compose.runOnIdle { vm.more("MCP servers") }
        await { compose.onAllNodes(hasTestTag("mcp-add") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("mcp-add").performClick()
        compose.onNodeWithTag("mcp-paste-input").performTextInput("https://mcp.example.com")
        reconnect(vm, fixture)
        compose.onNodeWithTag("mcp-paste-add").assertIsEnabled()
    }

    /** 275: the field's own Paste (a long press) arrives as one long change, and its copy goes as the Paste row's does. */
    @Test fun aKeyPastedByALongPressComesOffTheClipboardToo() = withFixture { vm, fixture, _, _ ->
        openKeyPage(vm, fixture)
        val pasted = "synthetic-275-long-pasted-key"
        holdClip(pasted, "synthetic-275")
        compose.onNodeWithTag("add-provider-key").performTextInput(pasted)
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        await { savedEnvKey(fixture) }
        await { !clipboard.hasPrimaryClip() }
    }

    /** 275: a key typed by hand says nothing about the clipboard, so what is on it stays. */
    @Test fun aTypedKeyLeavesTheClipboardAlone() = withFixture { vm, fixture, _, _ ->
        openKeyPage(vm, fixture)
        holdClip("synthetic-275-other-copy", "synthetic-275-other")
        compose.onNodeWithTag("add-provider-key").performTextInput("typed-275")
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        await { savedEnvKey(fixture) }
        compose.waitForIdle()
        assertEquals("synthetic-275-other-copy", clipText())
    }

    /** 275: a key pasted over a selected key of the same length still arrives as one long change, so its copy comes off too. */
    @Test fun aKeyPastedOverAnotherKeyOfTheSameLengthComesOffTheClipboard() = withFixture { vm, fixture, _, _ ->
        openKeyPage(vm, fixture)
        // Both 27 characters and both opening "sk-": only the 24 in the middle change, and the same length means no growth to go by.
        val selected = "sk-" + "old-key-" + "a".repeat(16)
        val pasted = "sk-" + "new-key-" + "b".repeat(16)
        compose.onNodeWithTag("add-provider-key").performTextInput(selected)
        holdClip(pasted, "synthetic-275-replaced")
        compose.onNodeWithTag("add-provider-key").performTextReplacement(pasted)
        assertEquals(pasted, clipText())
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        await { savedEnvKey(fixture) }
        await { !clipboard.hasPrimaryClip() }
    }

    private val clipboard get() = app.getSystemService(ClipboardManager::class.java)

    private fun holdClip(text: String, label: String) = compose.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText(label, text)) }

    private fun clipText(): String? = compose.runOnIdle { clipboard.primaryClip?.getItemAt(0)?.text?.toString() }

    private fun savedEnvKey(fixture: NativeExperienceFixture) =
        fixture.requests.any { it.string("path") == "/api/env" && it.string("method") == "PUT" }

    private fun openKeyPage(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:openai").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider-key").fetchSemanticsNodes().isNotEmpty() }
    }

    /** A provider's key page with [pasted] typed in by the page's own Paste row. */
    private fun pasteAKey(vm: BeaconViewModel, fixture: NativeExperienceFixture, pasted: String) {
        openKeyPage(vm, fixture)
        holdClip(pasted, "synthetic-275")
        compose.onNode(hasText("Paste") and hasClickAction()).performScrollTo().performClick()
        compose.onNodeWithTag("add-provider-save-key").assertIsEnabled()
    }

    private fun startAddingProvider(vm: BeaconViewModel, fixture: NativeExperienceFixture) {
        fixture.providerSetupFixture = true
        compose.runOnIdle { vm.more("Providers & models") }
        await { vm.ui.value.morePage == "Providers & models" }
        await { compose.onAllNodes(hasTestTag("add-provider") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        scrollTo(hasTestTag("add-provider")); compose.onNodeWithTag("add-provider").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider:openai").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun addSyntheticKey() {
        compose.onNodeWithTag("add-provider:openai").performScrollTo().performClick()
        compose.onNodeWithTag("add-provider-key").performScrollTo().performTextInput("synthetic-key")
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("add-provider-model:new-model").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun addingAProviderClearsTheLiveFailureOfItsOwnCatalogue() = withFixture { vm, fixture, _, _ ->
        fixture.providerSetupFixture = true
        compose.runOnIdle { vm.more("Providers & models") }
        await { dev.hermes.android.ui.modelCatalogLoaded(vm.data.value["picker:models"]) == true }
        fixture.liveModelCue = { 500 to json("detail" to "Failed to list model options") }
        compose.onNodeWithTag("providers-refresh-models").performScrollTo().performClick()
        await { dev.hermes.android.ui.modelCatalogLoaded(vm.data.value["picker:models"]) == false }
        fixture.liveModelCue = null
        startAddingProvider(vm, fixture)
        addSyntheticKey()
        back()
        await { vm.ui.value.morePage == "Providers & models" }
        compose.onNodeWithText("Couldn't load providers").assertDoesNotExist()
        assertEquals(true, dev.hermes.android.ui.modelCatalogLoaded(vm.data.value["picker:models"]))
    }

    @Test fun modelsPageShowsOnlyConfiguredProviders() = withFixture { vm, fixture, _, _ ->
        fixture.providerSetupFixture = true; fixture.providerKeyConfigured = true
        compose.runOnIdle { vm.more("Providers & models") }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("provider:fixture").fetchSemanticsNodes().isNotEmpty() }
        scrollTo(hasTestTag("provider:fixture")); compose.onNodeWithTag("provider:fixture").assertExists()
        scrollTo(hasTestTag("provider:openai")); compose.onNodeWithTag("provider:openai").assertExists()
        compose.onAllNodesWithTag("provider:unsigned").assertCountEquals(0)
    }

    @Test fun providerInventoryIsSearchableAndMarksConfiguredRows() = withFixture { vm, fixture, _, _ ->
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:fixture").assertTextContains("In use", substring = true)
        compose.onNodeWithTag("add-provider:openai").assertExists()
        compose.onNodeWithTag("add-provider-search").performTextInput("openai")
        compose.onNodeWithTag("add-provider:openai").assertExists()
        compose.onAllNodesWithTag("add-provider:fixture").assertCountEquals(0)
    }

    @Test fun customEndpointIsValidatedSavedAndListed() = withFixture { vm, fixture, _, _ ->
        fixture.providerCustomAvailable = true
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:new-custom").performScrollTo().performClick()
        compose.onNodeWithTag("add-custom-name").performScrollTo().performTextInput("Synthetic endpoint")
        compose.onNodeWithTag("add-custom-url").performScrollTo().performTextInput("https://example.invalid/v1")
        compose.onNodeWithTag("add-custom-validate").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("custom-model").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("custom-model").performClick()
        scrollTo(hasTestTag("add-custom-save")); compose.onNodeWithTag("add-custom-save").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("add-provider-model:custom-model").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("add-provider-not-now").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("providers-page").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        scrollTo(hasTestTag("provider:custom-test")); compose.onNodeWithTag("provider:custom-test").assertExists()
        assertEquals("fixture", fixture.providerDefault)
    }

    /** What was typed for an endpoint is still there after a look at a chat, on the step it was left. */
    @Test fun aHalfTypedEndpointSurvivesALookAtAChat() = withFixture { vm, fixture, _, _ ->
        fixture.providerCustomAvailable = true
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:new-custom").performScrollTo().performClick()
        compose.onNodeWithTag("add-custom-name").performScrollTo().performTextInput("Synthetic endpoint")
        compose.onNodeWithTag("add-custom-url").performScrollTo().performTextInput("https://example.invalid/v1")
        compose.onNodeWithTag("add-custom-validate").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-custom-model").fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { vm.tab("Chat") }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-custom-model").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle { vm.more("Add provider") }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("custom-model").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("custom-model").performClick()
        scrollTo(hasTestTag("add-custom-save")); compose.onNodeWithTag("add-custom-save").performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("add-provider-model:custom-model").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun backWhileAnEndpointIsCheckedStaysOnTheList() = withFixture { vm, fixture, _, _ ->
        fixture.providerCustomAvailable = true
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:new-custom").performScrollTo().performClick()
        compose.onNodeWithTag("add-custom-name").performScrollTo().performTextInput("Synthetic endpoint")
        compose.onNodeWithTag("add-custom-url").performScrollTo().performTextInput("https://example.invalid/v1")
        fixture.holdEndpointCheck.set(true)
        try {
            compose.onNodeWithTag("add-custom-validate").performScrollTo().performClick()
            assertTrue(fixture.endpointCheckHeld.await(10, java.util.concurrent.TimeUnit.SECONDS))
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
            compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider:openai").fetchSemanticsNodes().isNotEmpty() }
        } finally { fixture.releaseEndpointCheck.countDown() }
        android.os.SystemClock.sleep(1_500); compose.waitForIdle()
        compose.onAllNodesWithTag("add-custom-model").assertCountEquals(0)
        compose.onNodeWithTag("add-provider:openai").assertExists()
    }

    @Test fun configuredProviderKeyCanBeReplaced() = withFixture { vm, fixture, _, _ ->
        fixture.providerKeyConfigured = true
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:openai").performScrollTo().performClick()
        compose.onNodeWithTag("add-provider-replace-key").performScrollTo().performClick()
        compose.onNodeWithTag("add-provider-key").performScrollTo().performTextInput("replacement-key")
        compose.onNodeWithTag("add-provider-save-key").performScrollTo().performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("add-provider-model:new-model").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(fixture.requests.any { it.string("path") == "/api/providers/validate" && it.string("method") == "POST" })
        assertTrue(fixture.requests.any { it.string("path") == "/api/env" && it.string("method") == "PUT" && it.string("profile") == "default" })
    }

    @Test fun configuredOAuthCanSignInAgain() = withFixture { vm, fixture, _, _ ->
        fixture.providerOAuthConfigured = true
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:oauth-test").performScrollTo().performClick()
        compose.onNodeWithTag("add-provider-sign-in-again").performScrollTo().performClick()
        compose.onNodeWithText("Sign in").performScrollTo().performClick()
        await { fixture.requests.any { it.string("path") == "/api/providers/oauth/oauth-test/start" } }
    }

    @Test fun oauthSetupShowsItsModelsAfterApproval() = withFixture { vm, fixture, _, _ ->
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:oauth-test").performScrollTo().performClick()
        compose.onNodeWithText("Sign in").performScrollTo().performClick()
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("add-provider-model:oauth-model").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(fixture.providerOAuthConfigured)
        compose.onNodeWithTag("add-provider-not-now").performScrollTo().performClick()
        assertEquals("fixture", fixture.providerDefault)
    }

    /** The lock closes the page while the browser is in front: the same sign-in is there afterwards, and it finishes without a second start. */
    @Test fun aWaitingSignInIsStillThereWhenItsPageWasClosed() = withFixture { vm, fixture, _, _ ->
        fixture.providerOAuthWaiting = true
        startAddingProvider(vm, fixture)
        compose.onNodeWithTag("add-provider:oauth-test").performScrollTo().performClick()
        compose.onNodeWithText("Sign in").performScrollTo().performClick()
        fun code() = compose.onAllNodesWithText("ABCD-1234", substring = true).fetchSemanticsNodes().isNotEmpty()
        compose.waitUntil(20_000) { code() }
        compose.runOnIdle { vm.tab("Chat") }
        compose.waitUntil(10_000) { !code() }
        compose.runOnIdle { vm.more("Add provider") }
        compose.waitUntil(10_000) { code() }
        fixture.providerOAuthWaiting = false
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("add-provider-model:oauth-model").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, fixture.requests.count { it.string("path") == "/api/providers/oauth/oauth-test/start" })
    }

    @Test fun addingAKeyCanSetTheDefaultModel() = withFixture { vm, fixture, _, _ ->
        startAddingProvider(vm, fixture); addSyntheticKey()
        compose.onNodeWithTag("add-provider-model:new-model").performClick()
        compose.waitUntil(20_000) { fixture.providerDefault == "openai" }
        compose.waitUntil(20_000) { compose.onAllNodesWithTag("providers-page").fetchSemanticsNodes().isNotEmpty() }
        assertTrue(fixture.requests.any { it.string("path") == "/api/providers/validate" && it.string("method") == "POST" })
        assertTrue(fixture.requests.any { it.string("path") == "/api/profiles/default/model" && it.string("method") == "PUT" })
    }

    @Test fun addingAKeyUsesTheViewedProfile() = withFixture { vm, fixture, _, _ ->
        fixture.providerSetupFixture = true
        await { vm.phoneSettings.bots.value.profiles.any { it.profile == "coder" } && !vm.phoneSettings.bots.value.loading }
        compose.runOnIdle { vm.openSettingsProfileTool("coder", "Providers & models") }
        await { vm.settingsProfile.value == "coder" && vm.ui.value.morePage == "Providers & models" && !vm.settingsProfileSelecting.value }
        await { compose.onAllNodes(hasTestTag("add-provider") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
        scrollTo(hasTestTag("add-provider")); compose.onNodeWithTag("add-provider").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider:openai").fetchSemanticsNodes().isNotEmpty() }
        addSyntheticKey()
        compose.onNodeWithTag("add-provider-not-now").performScrollTo().performClick()
        assertEquals(true, fixture.providerKeysByProfile["coder"])
        assertTrue(fixture.providerKeysByProfile["default"] != true)
    }

    /** Row 462: he adds a key from the profile page and goes back without picking a model. */
    @Test fun theProfilePageKnowsAProviderAddedFromIt() = withFixture { vm, fixture, _, _ ->
        fixture.providerSetupFixture = true; fixture.providersStartEmpty = true
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-add-provider")); compose.onNodeWithTag("profile-add-provider").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("add-provider:openai").fetchSemanticsNodes().isNotEmpty() }
        addSyntheticKey()
        compose.onNodeWithTag("add-provider-not-now").performScrollTo().performClick()
        await { vm.ui.value.morePage == "Profiles" && vm.phoneSettings.bots.value.run { selected?.profile == "coder" && !loading } }
        scrollTo(hasTestTag("profile-model")); compose.onNodeWithTag("profile-model").assertIsDisplayed()
        compose.onAllNodesWithTag("profile-add-provider").assertCountEquals(0)
        assertEquals("the model sheet offers it", listOf("openai" to "new-model"), vm.phoneSettings.botModels.value)
    }

    @Test fun addingAKeyCanLeaveTheDefaultAlone() = withFixture { vm, fixture, _, _ ->
        startAddingProvider(vm, fixture); addSyntheticKey()
        compose.onNodeWithTag("add-provider-not-now").performScrollTo().performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("providers-page").fetchSemanticsNodes().isNotEmpty() }
        compose.waitForIdle()
        scrollTo(hasTestTag("provider:openai"))
        compose.onNodeWithTag("provider:openai").assertTextContains("New Model", substring = true)
        assertEquals("fixture", fixture.providerDefault)
        assertTrue(fixture.requests.none { it.string("path") == "/api/profiles/default/model" && it.string("method") == "PUT" })
    }

    @Test fun providersAndModelsForAnotherProfileNamesItAndHidesThisChat() = withFixture { vm, _, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        compose.runOnIdle { vm.openSettingsProfileTool("coder", "Providers & models") }
        await { vm.ui.value.morePage == "Providers & models" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value }
        compose.onNodeWithText("Profile · Coder").assertIsDisplayed()
        compose.onNodeWithText("This chat").assertDoesNotExist()
    }

    @Test fun anotherProfilesDefaultModelRowRefreshesAndWritesOnlyThatProfile() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        val start = fixture.requests.size
        fun reads() = fixture.requests.drop(start).filter { it.string("path") == "/api/model/options" && it.string("method") == "GET" }
        val key = "providers:models:coder"
        compose.runOnIdle { vm.openSettingsProfileTool("coder", "Providers & models") }
        await { vm.ui.value.morePage == "Providers & models" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value }
        await {
            val live = vm.data.value[key]?.optLong("_live_at") ?: 0L
            reads().any { it.string("profile") == "coder" && "refresh=true" !in it.string("query") } && key !in vm.refreshing.value &&
                System.currentTimeMillis() - live in 0 until dev.hermes.android.data.MODEL_LIVE_AGE
        }
        val before = reads().size
        scrollTo(hasTestTag("providers-refresh-models"))
        compose.onNodeWithTag("providers-refresh-models").performClick()
        await { reads().drop(before).any { it.string("profile") == "coder" && "refresh=true" in it.string("query") } }
        scrollTo(hasTestTag("providers-default-model"))
        compose.onNodeWithTag("providers-default-model").assertTextContains("Coder Model", substring = true).performClick()
        await { vm.phoneSettings.bots.value.run { selected?.profile == "coder" && editing && !loading } }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("profile-model:fixture:other-model").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("profile-model:fixture:other-model").performClick()
        await { fixture.isolationModels["coder"] == "other-model" && !vm.phoneSettings.bots.value.saving && !vm.phoneSettings.bots.value.editing }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("providers-default-model") and hasText("Other Model", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val requests = fixture.requests.drop(start)
        val put = requests.single { it.string("path").startsWith("/api/profiles/") && it.string("path").endsWith("/model") }
        assertEquals("PUT", put.string("method"))
        assertEquals("/api/profiles/coder/model", put.string("path"))
        val body = put.getJSONObject("body")
        assertEquals(setOf("provider", "model"), body.keys().asSequence().toSet())
        assertEquals("fixture", body.getString("provider"))
        assertEquals("other-model", body.getString("model"))
        assertTrue(requests.none { it.string("path") in setOf("/api/model/set", "/api/model/info", "/api/config") })
        assertEquals("default-model", fixture.isolationModels["default"])
        assertEquals("default", vm.ui.value.profile)
    }

    @Test fun voiceAndCallsNamesTheOpenProfileAndNotTheOneBeingEdited() = withFixture { vm, _, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        val rows = org.json.JSONArray("""[{"name":"default","display_name":"Household"},{"name":"coder","display_name":"Coder"}]""")
        fun profiles(value: org.json.JSONArray) = compose.runOnIdle { vm.storeData("navigation-profiles", org.json.JSONObject().put("profiles", value)) }
        profiles(rows)
        compose.runOnIdle { vm.more("Beacon") }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Profile · Household").fetchSemanticsNodes().size == 1 }
        compose.runOnIdle { vm.openSettingsProfileTool("coder", "Providers & models") }
        await { vm.ui.value.morePage == "Providers & models" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value }
        profiles(rows)
        compose.runOnIdle { vm.more("Beacon") }
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Profile · Household").fetchSemanticsNodes().size == 1 }
        assertEquals("coder", vm.settingsProfile.value)
        profiles(org.json.JSONArray().put(rows.getJSONObject(0)))
        compose.waitUntil(5_000) { compose.onAllNodesWithText("Profile · ", substring = true).fetchSemanticsNodes().isEmpty() }
    }

    @Test fun renamingAnOpenProfileMovesItsPageAndBothLists() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-rename")); compose.onNodeWithTag("profile-rename").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("rename-profile-name").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("rename-profile-name").performTextReplacement("planner")
        compose.onNodeWithTag("rename-profile-save").performClick()
        await {
            vm.settingsProfile.value == "planner" && vm.phoneSettings.bots.value.selected?.profile == "planner" &&
                !vm.phoneSettings.bots.value.loading && !vm.settingsProfileSelecting.value &&
                vm.phoneSettings.bots.value.profiles.any { it.profile == "planner" }
        }
        compose.waitUntil(5_000) { vm.data.value["navigation-profiles"]?.rows("profiles")?.any { it.string("name") == "planner" } == true }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("rename-profile-name").fetchSemanticsNodes().isEmpty() }
        assertEquals("Profiles", vm.ui.value.morePage)
        assertEquals("default", vm.ui.value.profile)
        assertTrue(vm.phoneSettings.bots.value.profiles.none { it.profile == "coder" })
        assertTrue(fixture.requests.any { it.string("method") == "PATCH" && it.string("path") == "/api/profiles/coder" && it.getJSONObject("body").getString("new_name") == "planner" })
    }

    @Test fun renamingTheActiveProfileKeepsItsOpenPageAndMovesTheActiveClient() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        compose.runOnIdle { vm.switchProfile("coder") }
        // Wait for the switch's confirmed paint (which lands on the hub), not its provisional profile change.
        await { vm.ui.value.profile == "coder" && vm.ui.value.morePage.isBlank() && !vm.settingsProfileSelecting.value && vm.ui.value.connected }
        compose.waitForIdle()
        compose.runOnIdle { vm.more("Profiles") }
        await { vm.ui.value.morePage == "Profiles" && vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        compose.waitForIdle()
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-rename")); compose.onNodeWithTag("profile-rename").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("rename-profile-name").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("rename-profile-name").performTextReplacement("planner")
        compose.onNodeWithTag("rename-profile-save").performClick()
        await {
            vm.ui.value.profile == "planner" && vm.ui.value.morePage == "Profiles" && vm.settingsProfile.value == "planner" &&
                vm.phoneSettings.bots.value.selected?.profile == "planner" && !vm.settingsProfileSelecting.value && !vm.phoneSettings.bots.value.loading
        }
        await { vm.phoneSettings.bots.value.profiles.any { it.profile == "planner" } && vm.phoneSettings.bots.value.profiles.none { it.profile == "coder" } }
        compose.waitUntil(5_000) { vm.data.value["navigation-profiles"]?.rows("profiles")?.any { it.string("name") == "planner" } == true }
        assertEquals("planner", vm.client?.scope?.profile)
        assertTrue(fixture.requests.any { it.string("method") == "PATCH" && it.string("path") == "/api/profiles/coder" && it.getJSONObject("body").getString("new_name") == "planner" })
    }

    @Test fun providersDefaultModelRowOpensTheProfilesPickerAndSavesOnePick() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        compose.runOnIdle { vm.openProviderDefaults("default", sheet = true) }
        await {
            vm.ui.value.morePage == "Providers & models" && vm.settingsProfile.value == "default" && !vm.settingsProfileSelecting.value &&
                vm.phoneSettings.bots.value.selected?.profile == "default" && vm.phoneSettings.bots.value.editing && !vm.phoneSettings.bots.value.loading
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("profile-model-sheet").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("profile-model:fixture:other-model").performClick()
        await { fixture.isolationModels["default"] == "other-model" && !vm.phoneSettings.bots.value.saving && !vm.phoneSettings.bots.value.editing }
        await { vm.data.value["navigation-profiles"]?.rows("profiles")?.firstOrNull { it.string("name") == "default" }?.string("model") == "other-model" }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("providers-default-model") and hasText("Other Model", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        val puts = fixture.requests.filter { it.string("method") == "PUT" && it.string("path") == "/api/profiles/default/model" }
        assertEquals(1, puts.size)
        assertEquals("other-model", puts.single().getJSONObject("body").getString("model"))
        assertTrue(fixture.requests.none { it.string("path") == "/api/model/set" || it.string("path") == "/api/config" })
    }

    @Test fun writeItForMeReplacesTheOpenProfilesDescriptionFromDescribeAuto() = withFixture { vm, fixture, _, _ ->
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder")); compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-description")); compose.onNodeWithTag("profile-description").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("edit-role-write").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("edit-role-write").performClick()
        await { fixture.requests.any { it.string("method") == "POST" && it.string("path") == "/api/profiles/coder/describe-auto" } }
        await { vm.phoneSettings.bots.value.selected?.description == "Synthetic auto description" && !vm.profileAdmin.state.value.busy }
        await { compose.onAllNodesWithTag("edit-role-field").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("profile-description").assertTextContains("Synthetic auto description")
        assertEquals(1, fixture.requests.count { it.string("method") == "POST" && it.string("path") == "/api/profiles/coder/describe-auto" })
        assertTrue(fixture.requests.none { it.string("method") == "PUT" && it.string("path") == "/api/profiles/coder/description" })
    }

    /**
     * 460 M1/S4: a Tools page opened for another profile saves that profile, and this chat's page never moves. The step waits for the
     * visible row, which the app before this round also draws, so that app reaches the tap and answers with the signed-in profile:
     * "expected coder, was default". Reading a per-profile data key here instead would only time out.
     */
    @Test fun aToolSwitchForAnotherProfileSavesThatProfileAndLeavesThisChatAsItWas() = withFixture { vm, fixture, _, _ ->
        fixture.toolEnabled = false
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        // This chat's own page first, so the signed-in record it draws exists before the other profile is opened.
        compose.runOnIdle { vm.more("Tools & commands") }
        await { vm.ui.value.morePage == "Tools & commands" && vm.data.value["native-tools"]?.rows("items")?.isNotEmpty() == true }
        val signedIn = requireNotNull(vm.data.value["native-tools"]).toString()
        compose.runOnIdle { vm.openSettingsProfileTool("coder", "Tools & commands") }
        await { vm.ui.value.morePage == "Tools & commands" && vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("tool-row:web")).fetchSemanticsNodes().isNotEmpty() }
        scrollTo(hasTestTag("tool-row:web")); compose.onNodeWithTag("tool-row:web").performClick()
        await { fixture.requests.any { it.string("method") == "PUT" && it.string("path") == "/api/tools/toolsets/web" } }
        val put = fixture.requests.last { it.string("method") == "PUT" && it.string("path") == "/api/tools/toolsets/web" }
        assertEquals("the save names the page's own profile", "coder", put.getJSONObject("body").getString("profile"))
        await { vm.data.value["native-tools:coder"]?.rows("items")?.firstOrNull { it.string("name") == "web" }?.getBoolean("enabled") == true }
        assertEquals("this chat's own record still shows what it read", signedIn, vm.data.value["native-tools"]?.toString())
    }

    /**
     * 460 S3: Hermes' own confirmation makes the copy saved for the page stale, so a visit inside the two-minute window reads it again.
     * Coder's page, not the signed-in one: leaving it unbinds that profile's client, so the save cannot re-read for the page and only the
     * second invalidate keeps the old value off the screen. With that line taken out the last step reads "expected on, was off".
     */
    @Test fun aSwitchConfirmedAfterTheOwnerLeftIsReadAgainOnTheWayBack() = withFixture { vm, fixture, _, _ ->
        fixture.toolEnabled = false
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        val reads = { fixture.requests.count { it.string("method") == "GET" && it.string("path") == "/api/tools/toolsets" } }
        fun openCoderTools() = compose.runOnIdle { vm.openSettingsProfileTool("coder", "Tools & commands") }
        fun settled(since: () -> Boolean) = await { vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value && since() && "native-tools:coder" !in vm.refreshing.value }
        fun shownRow() { compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("tool-row:web")).fetchSemanticsNodes().isNotEmpty() }; compose.waitForIdle() }
        openCoderTools(); settled { reads() >= 1 }; shownRow()
        compose.onNodeWithTag("tool-row:web").assertIsOff()
        fixture.holdNextToolOperation.set(true)
        try {
            scrollTo(hasTestTag("tool-row:web")); compose.onNodeWithTag("tool-row:web").performClick()
            assertTrue(fixture.toolOperationCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
            // S3: leave Settings while the save is on its way and come back; Hermes still holds the old value, so that visit saves it as fresh.
            compose.runOnIdle { vm.closeSettingsProfile() }
            await { vm.settingsProfile.value != "coder" && !vm.settingsProfileSelecting.value }
            val duringTheSave = reads()
            openCoderTools(); settled { reads() > duringTheSave }; shownRow()
            compose.onNodeWithTag("tool-row:web").assertIsOff()
            val beforeTheConfirmation = reads()
            fixture.releaseToolOperation.countDown()
            await { fixture.toolEnabledFor("coder") }
            compose.waitForIdle()
            compose.runOnIdle { vm.closeSettingsProfile() }
            await { vm.settingsProfile.value != "coder" && !vm.settingsProfileSelecting.value }
            openCoderTools()
            // The confirmation made that saved copy stale, so this visit inside the two-minute window reads Hermes again.
            // Without that second read nothing comes, so the wait may end empty: the switch itself decides.
            runCatching { settled { reads() > beforeTheConfirmation } }; shownRow()
            compose.onNodeWithTag("tool-row:web").assertIsOn()
        } finally { fixture.releaseToolOperation.countDown() }
    }

    /**
     * 460 S2: the owner taps a switch on another profile's page and leaves before the refusal lands. The list the tap moved takes its old
     * value back, so the next visit finds what Hermes still holds. Asking whether the page's client is the account's own client skips that
     * clean-up here, and the switch stays on: "expected off, was on".
     */
    @Test fun aRefusedSwitchIsPutBackAfterTheOwnerLeftThePage() = withFixture { vm, fixture, _, _ ->
        fixture.toolEnabled = false
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        fun coderWeb() = vm.data.value["native-tools:coder"]?.rows("items")?.firstOrNull { it.string("name") == "web" }?.getBoolean("enabled")
        compose.runOnIdle { vm.openSettingsProfileTool("coder", "Tools & commands") }
        await { vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value && coderWeb() == false }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("tool-row:web")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tool-row:web").assertIsOff()
        fixture.rejectToolSave.set(true)
        fixture.holdNextToolOperation.set(true)
        try {
            scrollTo(hasTestTag("tool-row:web")); compose.onNodeWithTag("tool-row:web").performClick()
            assertTrue(fixture.toolOperationCaptured.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals("the tap moved Coder's list", true, coderWeb())
            // Off the page, and Coder's client is still bound: only the signed-in check can tell this list is the one the tap moved.
            compose.runOnIdle { vm.more("Profiles") }
            await { vm.ui.value.morePage == "Profiles" }
            fixture.releaseToolOperation.countDown()
            // A bounded wait, so the old code's missing put-back reads "expected false, was true" rather than a wait timeout.
            val deadline = System.currentTimeMillis() + 5_000
            while (coderWeb() != false && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertEquals("Hermes never accepted it, so the list takes the old value back", false, coderWeb())
        } finally {
            fixture.releaseToolOperation.countDown(); fixture.rejectToolSave.set(false)
        }
    }

    /** Hermes saved the change and only its answer got lost: the switch shows what Hermes holds, not the value from before the tap. */
    @Test fun aSwitchWhoseAnswerGotLostShowsWhatHermesSaved() = withFixture { vm, fixture, _, _ ->
        fixture.toolEnabled = false
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        compose.runOnIdle { vm.openSettingsProfileTool("coder", "Tools & commands") }
        await { vm.settingsProfile.value == "coder" && !vm.settingsProfileSelecting.value && "native-tools:coder" !in vm.refreshing.value }
        compose.waitUntil(10_000) { compose.onAllNodes(hasTestTag("tool-row:web")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tool-row:web").assertIsOff()
        fixture.loseToolSaveAnswer.set(true)
        scrollTo(hasTestTag("tool-row:web")); compose.onNodeWithTag("tool-row:web").performClick()
        await { fixture.toolEnabledFor("coder") && !fixture.loseToolSaveAnswer.get() }
        compose.waitUntil(5_000) { compose.onAllNodes(hasText("Couldn't finish. Try again.")).fetchSemanticsNodes().isNotEmpty() }
        val deadline = System.currentTimeMillis() + 5_000
        while (vm.data.value["native-tools:coder"]?.rows("items")?.firstOrNull { it.string("name") == "web" }?.getBoolean("enabled") != true && System.currentTimeMillis() < deadline) Thread.sleep(10)
        compose.waitForIdle()
        compose.onNodeWithTag("tool-row:web").assertIsOn()
    }

    @Test fun aWaitingMemoryChangeShowsEverythingBeforeApplyAndKeepsItsTitleAfter() = withFixture { vm, fixture, _, _ ->
        val before = "Keep Fridays free. " + "Leave room before booking a call. ".repeat(7) + "Keep the June exception."
        val after = before.replace("Fridays", "Mondays")
        val summary = "background review consolidation (patch on user): patch span 'Fridays'".padEnd(200, '…')
        val waiting = java.util.concurrent.atomic.AtomicBoolean(true)
        fixture.cue = { path -> when (path) {
            PENDING_CHANGES_PATH -> 200 to json("rows" to JSONArray().apply {
                if (waiting.get()) put(json("id" to "review-155", "subsystem" to "memory", "action" to "patch",
                    "summary" to summary, "target" to "user", "changes_incomplete" to false,
                    "changes" to JSONArray().put(json("op" to "change", "old" to before, "new" to after))))
            })
            PENDING_DECISION_PATH -> { waiting.set(false); 200 to json("ok" to true, "rows" to JSONArray().put(
                json("id" to "fresh-review", "subsystem" to "memory", "action" to "add", "gist" to "Fresh from the decision"))) }
            else -> null
        } }
        compose.runOnIdle { vm.more("Memory") }
        await { compose.onAllNodesWithTag("event-face:review-155", useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("event-face:review-155", useUnmergedTree = true).assertTextEquals("Change a note · About you")
        for (words in listOf("To remove\n$before", "To add\n$after")) {
            val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
            compose.onNodeWithText(words, useUnmergedTree = true)
                .performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
            assertEquals(words.length, layouts.single().let { it.getLineEnd(it.lineCount - 1) })
        }
        compose.onNodeWithText("background review consolidation", substring = true, useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("patch span", substring = true, useUnmergedTree = true).assertDoesNotExist()
        val reads = fixture.requests.count { it.string("path") == PENDING_CHANGES_PATH }
        compose.onNodeWithTag("waiting-apply:review-155").performScrollTo().performClick()
        await { !waiting.get() && compose.onAllNodesWithTag("event-row:review-155").fetchSemanticsNodes().isNotEmpty() }
        await { compose.onAllNodesWithTag("waiting-apply:fresh-review").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(reads, fixture.requests.count { it.string("path") == PENDING_CHANGES_PATH })
        compose.onNodeWithText("Change a note", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("About you", useUnmergedTree = true).assertExists()
        compose.onNodeWithTag("waiting-apply:review-155").assertDoesNotExist()
    }

    @Test fun aWaitingNoteStandsOnMemoryAndAWaitingSkillOnSkills() = withFixture { vm, fixture, _, _ ->
        val rows = JSONArray()
            .put(json("id" to "note-1", "subsystem" to "memory", "action" to "replace", "target" to "user", "changes_incomplete" to false,
                "changes" to JSONArray().put(json("op" to "change", "old" to "Tea", "new" to "Coffee"))))
            .put(json("id" to "skill-1", "subsystem" to "skills", "action" to "patch", "name" to "weekly", "summary" to "Skill patched: weekly"))
        fixture.cue = { path -> if (path == PENDING_CHANGES_PATH) 200 to json("profile" to "default", "rows" to rows) else null }
        fun stands(tag: String) = compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
        for ((page, mine, other) in listOf(Triple("Memory", "note-1", "skill-1"), Triple("Skills", "skill-1", "note-1"))) {
            compose.runOnIdle { vm.more(page) }
            await { stands("waiting-apply:$mine") }
            assertFalse("$page shows only its own", stands("waiting-apply:$other"))
            compose.runOnIdle { vm.backFromSettings() }
        }
    }

    @Test fun aRefusedWaitingChangeSaysSoAfterBackAndKeepsItsReceiptOnReturn() = withFixture { vm, fixture, _, _ ->
        val entered = java.util.concurrent.CountDownLatch(1)
        val finish = java.util.concurrent.CountDownLatch(1)
        val reason = "No matching entry found to replace."
        val detail = "Approved 0 memory write(s)."
        val rows = JSONArray().put(json("id" to "a32e810f", "subsystem" to "memory", "action" to "replace",
            "target" to "memory", "changes_incomplete" to false, "changes" to JSONArray().put(json("op" to "change", "old" to "Tea", "new" to "Coffee"))))
        fixture.cue = { path -> when (path) {
            PENDING_CHANGES_PATH -> 200 to json("profile" to "default", "rows" to rows)
            PENDING_DECISION_PATH -> {
                entered.countDown(); check(finish.await(20, java.util.concurrent.TimeUnit.SECONDS))
                200 to json("ok" to false, "handled" to true, "detail" to detail, "message" to reason,
                    "lines" to JSONArray(listOf(detail, "Failed:", reason)), "profile" to "default", "rows" to rows)
            }
            else -> null
        } }
        val apply = "waiting-apply:a32e810f"
        fun open() {
            compose.runOnIdle { vm.more("Memory") }
            await { compose.onAllNodesWithTag("waiting-for-you").fetchSemanticsNodes().isNotEmpty() }
        }
        try {
            open()
            compose.onNodeWithTag(apply).performScrollTo().performClick()
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            compose.runOnIdle { vm.backFromSettings() }
            open()
            compose.onNodeWithTag(apply).assertDoesNotExist()
            compose.onNodeWithTag("event-badge:Working", useUnmergedTree = true).assertExists()
            compose.runOnIdle { vm.backFromSettings() }
            finish.countDown()
            await { vm.waitingRefusals.value.singleOrNull()?.id == "a32e810f" }
            open()
            await { compose.onAllNodesWithTag("waiting-refusal:a32e810f").fetchSemanticsNodes().isNotEmpty() }
            await { vm.waitingRefusals.value.isEmpty() }
            assertEquals(1, fixture.requests.count { it.string("path") == PENDING_DECISION_PATH })
        } finally { finish.countDown() }
    }

    @Test fun anotherProfilesWaitingChangeShowsIsAnsweredAndItsTidyUpLoads() = withFixture { vm, fixture, _, _ ->
        var waiting = true
        fixture.cue = { path -> when (path) {
            PENDING_CHANGES_PATH -> 200 to json("rows" to JSONArray().apply {
                if (waiting) put(json("id" to "w1", "subsystem" to "skills", "action" to "patch", "name" to "weekly", "summary" to "Synthetic change"))
            })
            PENDING_DECISION_PATH -> { waiting = false; 200 to json("ok" to true) }
            "/api/curator" -> 200 to json("enabled" to true, "paused" to false, "interval_hours" to 168, "last_run_at" to "2026-01-05T10:00:00+00:00")
            else -> null
        } }
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder"))
        compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-skills"))
        compose.onNodeWithTag("profile-skills").performClick()
        await { compose.onAllNodesWithTag("waiting-apply:w1").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("waiting-apply:w1").performClick()
        await { !waiting && compose.onAllNodesWithTag("waiting-apply:w1").fetchSemanticsNodes().isEmpty() }
        await { runCatching { scrollTo(hasTestTag("skills-tidy-up")) }.isSuccess }
        await { compose.onAllNodesWithTag("tidy-up-last").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("tidy-up-retry").assertDoesNotExist()
        fun asked(path: String) = fixture.requests.filter { it.string("path") == path }.map { it.string("profile") }
        // The Settings hub reads the signed-in profile's waiting list for its own badge, so only the page's read is looked for.
        assertTrue("the waiting list is read for the open profile", "coder" in asked(PENDING_CHANGES_PATH))
        assertEquals(listOf("coder"), asked(PENDING_DECISION_PATH))
        assertEquals(setOf("coder"), asked("/api/curator").toSet())
        assertEquals("default", vm.ui.value.profile)
    }

    /** A read that times out has no HTTP status: the profile page must still offer Retry, not the placeholder for ever. */
    @Test fun aProfilePageWhoseFirstReadTimedOutOffersRetryAndRetryLoadsIt() = withFixture { vm, fixture, _, _ ->
        var answers = false
        fixture.cue = { path ->
            if (path != HERMES_SETTINGS_PATH) null
            else if (!answers) throw java.net.SocketTimeoutException("Synthetic timeout")
            else 200 to json("profile" to "coder", "settings" to json("memory.memory_enabled" to true))
        }
        // No saved copy: the page would draw it in place of the placeholder.
        runBlocking { app.cache.delete(fixture.scope.copy(profile = "", session = ""), "screens") }
        await { vm.phoneSettings.bots.value.profiles.size == 3 && !vm.phoneSettings.bots.value.loading }
        scrollTo(hasTestTag("profile-open:coder"))
        compose.onNodeWithTag("profile-open:coder").performClick()
        await { vm.phoneSettings.bots.value.selected?.profile == "coder" && !vm.phoneSettings.bots.value.loading }
        await { runCatching { scrollTo(hasTestTag("profile-hermes-retry")) }.isSuccess }
        answers = true
        compose.onAllNodesWithTag("profile-hermes-retry").onFirst().performClick()
        await { runCatching { scrollTo(hasTestTag("profile-hermes:more")) }.isSuccess }
        compose.onNodeWithTag("profile-hermes-retry").assertDoesNotExist()
    }
}
