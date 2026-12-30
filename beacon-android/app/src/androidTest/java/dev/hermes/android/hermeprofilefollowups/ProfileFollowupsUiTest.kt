package dev.hermes.android.hermeprofilefollowups

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.data.DESCRIBE_REFUSED
import dev.hermes.android.data.NativeBot
import dev.hermes.android.data.NativeBotSummary
import dev.hermes.android.data.NativeBotsState
import dev.hermes.android.data.NativeProfileAdminState
import dev.hermes.android.ui.EditRoleDialog
import dev.hermes.android.ui.NativeBotSettings
import dev.hermes.android.ui.ADD_PROVIDER_PAGE
import dev.hermes.android.ui.PROVIDERS_PAGE
import dev.hermes.android.ui.RenameProfileDialog
import dev.hermes.android.ui.SettingsOverview
import dev.hermes.android.ui.chatCommandSettingRoute
import dev.hermes.android.ui.profileSettingRoute
import dev.hermes.android.ui.profileSettingSearchEntries
import dev.hermes.android.uiux.gaps.showPage
import dev.hermes.android.uiux.gaps.withClientlessVm
import androidx.compose.material3.MaterialTheme
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.uiux.gaps.appFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.GapsOwner

/** Rows 462, 466 and 467 on a device: the Add a provider link, Write it for me and Rename profile, each with its tap's result. */
class ProfileFollowupsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val work = NativeBot("work", "Work", "Route work tasks", "", "provider-a", "model-a")
    private val home = NativeBot("default", "Default", "Daily help", "", "provider-a", "model-a")
    private val profiles = listOf(NativeBotSummary("default", "Default", "Daily help"), NativeBotSummary("work", "Work", ""))

    private fun showProfile(initial: NativeBotsState, models: List<Pair<String, String>>, settings: MutableList<Pair<String, String>> = mutableListOf(),
        renames: MutableList<String>? = mutableListOf()): () -> NativeBotsState {
        var state by mutableStateOf(initial)
        compose.showPage {
            NativeBotSettings(state, {}, {}, {}, { _, _ -> }, {}, {}, { profile, page -> settings += profile to page }, {}, models = models,
                onRename = renames?.let { list -> { profile -> list += profile } })
        }
        return { state }
    }

    // Row 462

    @Test fun aProfileWithNoModelsLinksToItsOwnProviders() {
        val settings = mutableListOf<Pair<String, String>>()
        showProfile(NativeBotsState(profiles = profiles, selected = work), models = emptyList(), settings = settings)
        compose.onNodeWithTag("profile-add-provider").assertIsDisplayed().assertTextContains("Add a provider").performClick()
        compose.runOnIdle { assertEquals(listOf("work" to ADD_PROVIDER_PAGE), settings) }
        compose.onAllNodesWithTag("profile-add-provider").assertCountEquals(1)
    }

    @Test fun aProfileWithModelsOrStillReadingHasNoProviderLink() {
        var state: NativeBotsState by mutableStateOf(NativeBotsState(profiles = profiles, selected = work))
        var models: List<Pair<String, String>> by mutableStateOf(listOf("provider-a" to "model-a"))
        compose.showPage { NativeBotSettings(state, {}, {}, {}, { _, _ -> }, {}, {}, { _, _ -> }, {}, models = models) }
        compose.onNodeWithTag("profile-model").assertIsDisplayed()
        compose.onNodeWithTag("profile-add-provider").assertDoesNotExist()
        // While Hermes is still answering, or answered with an error, an empty list is not "no models".
        compose.runOnIdle { models = emptyList(); state = state.copy(loading = true) }
        compose.onNodeWithTag("profile-add-provider").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(loading = false, error = "Synthetic profile failure") }
        compose.onNodeWithTag("profile-add-provider").assertDoesNotExist()
        compose.runOnIdle { state = state.copy(error = "") }
        compose.onNodeWithTag("profile-add-provider").assertIsDisplayed()
    }

    // Row 467

    @Test fun everyProfileButDefaultCanBeRenamedAndSaysItRestarts() {
        val renames = mutableListOf<String>()
        showProfile(NativeBotsState(profiles = profiles, selected = work), models = listOf("provider-a" to "model-a"), renames = renames)
        compose.onNodeWithTag("profiles-list").performScrollToNode(hasTestTag("profile-rename"))
        compose.onNodeWithTag("profile-rename").assertIsDisplayed().assertTextContains("Rename profile").assertTextContains("Restarts this profile").performClick()
        compose.runOnIdle { assertEquals(listOf("work"), renames) }
    }

    @Test fun theBuiltInProfileHasNoRenameRow() {
        showProfile(NativeBotsState(profiles = profiles, selected = home), models = listOf("provider-a" to "model-a"))
        compose.onNodeWithTag("profile-model").assertIsDisplayed()
        compose.onNodeWithTag("profile-rename").assertDoesNotExist()
    }

    // Needs the form's parameter calling, which 1.2.10 has not: a red run for the call takes a patched old app.
    @Test fun theRenameFormChecksTheNameAndSendsItOnce() {
        var admin by mutableStateOf(NativeProfileAdminState())
        var calling by mutableStateOf(false)
        val sent = mutableListOf<String>()
        compose.showPage { RenameProfileDialog("work", listOf("default", "work", "writer"), admin, calling, onRename = { sent += it }, onDismiss = {}) }
        compose.onNodeWithTag("rename-profile-name").assertTextContains("work")
        compose.onNodeWithTag("rename-profile-save").assertIsNotEnabled()
        compose.onNodeWithText("Restarts this profile").assertIsDisplayed()
        compose.onNodeWithTag("rename-profile-name").performTextReplacement("writer")
        compose.onNodeWithText("A profile with that name already exists.").assertIsDisplayed()
        compose.onNodeWithTag("rename-profile-save").assertIsNotEnabled()
        compose.onNodeWithTag("rename-profile-name").performTextReplacement("Planner Two")
        compose.onNodeWithTag("rename-profile-name").assertTextContains("planner-two")
        // A rename restarts the profile, which would cut the call.
        compose.runOnIdle { calling = true }
        compose.onNodeWithText("End the call first").assertIsDisplayed()
        compose.onNodeWithTag("rename-profile-save").assertIsNotEnabled()
        compose.runOnIdle { calling = false }
        compose.onNodeWithTag("rename-profile-save").assertIsEnabled().performClick()
        compose.runOnIdle { assertEquals(listOf("planner-two"), sent) }
        // Hermes' refusal is said in the form; the typed name stays so it can be changed.
        compose.runOnIdle { admin = NativeProfileAdminState(error = "A profile with that name already exists.") }
        compose.onNodeWithTag("rename-profile-error").assertIsDisplayed()
        compose.onNodeWithTag("rename-profile-name").assertTextContains("planner-two")
    }

    /** What the phone keeps by a profile's name follows a rename: here the assistant's profile; another profile's rename leaves it. */
    @Test fun aRenameMovesTheAssistantsProfileToTheNewName() = withClientlessVm(compose) { vm ->
        runBlocking { vm.setAssistantProfile("work").join() }
        compose.waitUntil(5_000) { vm.preferences.value.assistantProfile == "work" }
        compose.runOnUiThread { vm.profileRenamed("home", "house") }
        compose.runOnIdle { assertEquals("work", vm.preferences.value.assistantProfile) }
        compose.runOnUiThread { vm.profileRenamed("work", "planner") }
        compose.waitUntil(5_000) { vm.preferences.value.assistantProfile == "planner" }
    }

    // Row 466

    @Test fun writeItForMeKeepsTheTextUntilHermesAnswersAndSaysARefusal() {
        var admin by mutableStateOf(NativeProfileAdminState())
        var writes = 0
        compose.showPage { EditRoleDialog("work", "Route work tasks", admin, onSave = {}, onDismiss = {}, title = "Edit description", label = "Description", onWrite = { writes++ }) }
        compose.onNodeWithTag("edit-role-write").assertIsDisplayed().assertTextContains("Write it for me").performClick()
        compose.runOnIdle { assertEquals(1, writes); admin = NativeProfileAdminState(busy = true) }
        compose.onNodeWithTag("edit-role-writing", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithTag("edit-role-field").assertTextContains("Route work tasks")
        compose.onNodeWithTag("edit-role-save").assertTextContains("Save").assertIsNotEnabled()
        compose.onNodeWithTag("edit-role-write").assertIsNotEnabled()
        compose.runOnIdle { admin = NativeProfileAdminState(error = DESCRIBE_REFUSED) }
        compose.onNodeWithTag("edit-role-writing", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithTag("edit-role-error").assertIsDisplayed().assertTextContains(DESCRIBE_REFUSED)
        compose.onNodeWithTag("edit-role-field").assertTextContains("Route work tasks")
        compose.onNodeWithTag("edit-role-write").assertIsEnabled()
    }

    // Search and the hand-over routes

    @Test fun searchOpensEachFollowupDirectlyAndTheVoiceCommandOnce() {
        val opened = mutableListOf<String>()
        compose.setContent { MaterialTheme { SettingsOverview(emptyMap(), { opened += it }, entries = profileSettingSearchEntries()) } }
        compose.onNodeWithTag("settings-search").performTextInput("voice command")
        compose.onAllNodesWithText("Always answer aloud").assertCountEquals(1)
        compose.onNodeWithText("Always answer aloud").performClick()
        compose.runOnIdle { assertEquals(listOf(chatCommandSettingRoute("voice")), opened) }
        for ((query, row, id) in listOf(
            Triple("add a provider", hasText("Add a provider"), "add-provider"),
            Triple("provider default model", hasText("Default model") and hasText("Providers and models"), "provider-default-model"),
            Triple("write it for me", hasText("Write it for me"), "write-description"),
            Triple("rename profile", hasText("Rename profile"), "rename-profile"),
        )) {
            compose.onNodeWithTag("settings-search").performTextReplacement(query)
            compose.onNode(row).performClick()
            compose.runOnIdle { assertEquals(query, profileSettingRoute(id), opened.last()) }
        }
    }

    /** /tools, and search's Tools and provider rows, pass through a hand-over page; Back from where it landed skips it. */
    @Test fun backFromAPageAHandOverOpenedSkipsTheHandOver() = withClientlessVm(compose) { vm ->
        compose.runOnUiThread { vm.more("Profiles"); vm.more(chatCommandSettingRoute("tools")!!); vm.more("Tools & commands") }
        compose.runOnIdle { assertEquals("Tools & commands", vm.ui.value.morePage) }
        compose.runOnUiThread { vm.backFromSettings() }
        compose.runOnIdle { assertEquals("Profiles", vm.ui.value.morePage) }
    }

    @Test fun theRoleDialogWithoutWriterHasNoButton() {
        compose.showPage { EditRoleDialog("work", "Route work tasks", NativeProfileAdminState(), onSave = {}, onDismiss = {}) }
        compose.onNodeWithTag("edit-role-field").assertIsDisplayed()
        compose.onNodeWithTag("edit-role-write").assertDoesNotExist()
    }

    @Test fun chatCommandsOpenTheirOwnProfileRowsAndAStaleChatGetsTheLineInstead() = withClientlessVm(compose) { vm ->
        vm.openSyntheticChat("chat-1", scoped = true)
        for ((command, expected) in listOf(
            "personality" to "profile-setting:personality",
            "tools" to "profile-setting:open-tools",
            "voice" to "profile-setting:auto-speech",
            "busy" to "profile-setting:busy-input-mode",
        )) {
            compose.runOnIdle { vm.appFlow.update { it.copy(tab = "Chat", morePage = "", notice = "") }; vm.runSlashCommand(command) }
            compose.runOnIdle { assertEquals(command, "More", vm.ui.value.tab); assertEquals(command, expected, vm.ui.value.morePage) }
        }
        val source = BeaconViewModel::class.java.getDeclaredField("sourceScope").apply { isAccessible = true }
        val owner = BeaconViewModel::class.java.getDeclaredField("cachedOwnerScope").apply { isAccessible = true }
        compose.runOnIdle {
            src(vm, source, GapsOwner.session("chat-1").copy(profile = "coder"))
            src(vm, owner, GapsOwner.copy(profile = "coder"))
            vm.appFlow.update { it.copy(tab = "Chat", morePage = "", notice = "") }
            vm.runSlashCommand("voice")
        }
        compose.runOnIdle {
            assertEquals("", vm.ui.value.morePage)
            assertEquals("Change this for all chats in Settings.", vm.ui.value.notice)
        }
    }

    private fun src(vm: BeaconViewModel, field: java.lang.reflect.Field, value: Any?) {
        field.isAccessible = true
        field.set(vm, value)
    }

    @Test fun theProviderDefaultSheetIsConsumedOnceAndDroppedWhenItsPageIsLeft() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openProviderDefaults("work", sheet = true)
            assertTrue(vm.takeProviderSheet("work"))
            assertFalse(vm.takeProviderSheet("work"))
            vm.openProviderDefaults("work", sheet = true)
            vm.clearProviderSheet("work")
            assertFalse(vm.takeProviderSheet("work"))
            vm.openProviderDefaults("work", sheet = false)
            assertFalse(vm.takeProviderSheet("work"))
        }
    }
}
