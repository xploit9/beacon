package dev.hermes.android.hermeprofilefollowups

import dev.hermes.android.core.json
import dev.hermes.android.data.DESCRIBE_REFUSED
import dev.hermes.android.data.NativeOperationPolicy
import dev.hermes.android.data.chatCommandChangesProfile
import dev.hermes.android.data.chatCommandHiddenNotice
import dev.hermes.android.data.chatCommandProfileNotice
import dev.hermes.android.data.chatCommandSettings
import dev.hermes.android.data.profileRenamable
import dev.hermes.android.data.nativeCatalogCommands
import dev.hermes.android.ui.PROVIDERS_PAGE
import dev.hermes.android.ui.chatCommandSettingRoute
import dev.hermes.android.ui.mobileSlashCommands
import dev.hermes.android.ui.modelSearchMatches
import dev.hermes.android.ui.normalized
import dev.hermes.android.ui.profileHermesIsMoreSetting
import dev.hermes.android.ui.profileHermesSpec
import dev.hermes.android.ui.profileSettingId
import dev.hermes.android.ui.profileSettingRedirect
import dev.hermes.android.ui.profileSettingRoute
import dev.hermes.android.ui.profileSettingSearchEntries
import dev.hermes.android.ui.providerDefaultModelLabel
import dev.hermes.android.ui.providerDefaultsRoute
import dev.hermes.android.ui.providerModelsKey
import dev.hermes.android.ui.settingsMatchingEntries
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Rows 459, 462, 463, 466 and 467: what the follow-ups route to and the exact requests they may send. Compose behaviour is in androidTest. */
class ProfileFollowupsTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private fun source(path: String) = File(app, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    @Test fun reasoningSheetAlignsItsCardWithTheTitleAndLeavesTheLevelToTheChips() {
        val sheet = source("ui/NativeProfileHermesEditors.kt").substringAfter("fun ProfileHermesReasoningSheet(").substringBefore("fun ProfileHermesTimeZoneSheet(")
        assertTrue(sheet.contains("padding(horizontal = 20.dp)"))
        assertTrue(sheet.contains("showMeter = false"))
    }

    @Test fun anyUnsupportedSavedLevelKeepsItsOwnSelectedChip() {
        val choice = source("ui/NativeCatalog.kt").substringAfter("fun ReasoningChoice(").substringBefore("fun modelSubtitle(")
        assertTrue(choice.contains("selected.isNotBlank() && stop < 0"))
        assertTrue(choice.contains("if (savedUnavailable) selected"))
        assertTrue(choice.contains("if (savedUnavailable) FilterChip(selected = true, onClick = {}, enabled = false"))
    }
    private fun route(row: Int) = profileSettingSearchEntries().filter { it.row == row }.map { it.route }

    // Row 459: chat commands

    @Test fun theFourChatCommandsOpenTheSettingTheyChange() {
        assertEquals(profileSettingRoute("personality"), chatCommandSettingRoute("personality"))
        assertEquals(profileSettingRoute("open-tools"), chatCommandSettingRoute("/Tools"))
        assertEquals(profileSettingRoute("auto-speech"), chatCommandSettingRoute("voice"))
        assertEquals(profileSettingRoute("busy-input-mode"), chatCommandSettingRoute("BUSY"))
        assertEquals(setOf("personality", "tools", "voice", "busy"), chatCommandSettings.keys)
        // Each is a command the phone never sends to Hermes as a profile write, and each lands on Hermes' own key for it.
        for (name in chatCommandSettings.keys) assertTrue(name, chatCommandChangesProfile(name, ""))
        assertEquals(listOf("display.personality"), profileHermesSpec("personality")!!.keys)
        assertEquals(listOf("voice.auto_tts"), profileHermesSpec("auto-speech")!!.keys)
        assertEquals(listOf("display.busy_input_mode"), profileHermesSpec("busy-input-mode")!!.keys)
        // /tools is the profile's Tools page, which the Tools/MCP hand-over opens through openSettingsProfileTool.
        assertTrue(profileSettingRedirect(chatCommandSettingRoute("tools")!!))
        for (other in listOf("toolsets", "skin", "statusbar", "sb", "indicator", "approvals", "model", "reasoning")) assertNull(other, chatCommandSettingRoute(other))
    }

    @Test fun displayCommandsSayOnYourComputerAndNeverPointAtAPhoneSetting() {
        for (name in listOf("skin", "statusbar", "sb", "indicator", "/Skin")) {
            assertEquals(name, "On your computer", chatCommandProfileNotice(name))
            assertNull(name, chatCommandSettingRoute(name))
        }
        for (name in listOf("approvals", "toolsets", "codex-runtime", "wake")) assertEquals(name, "Change this for all chats in Settings.", chatCommandProfileNotice(name))
    }

    @Test fun hiddenTypedDisplayCommandsSayOnYourComputerWhileOtherHiddenBuiltinsKeepTheirLine() {
        for (draft in listOf("/skin", "/statusbar", "/sb", "/indicator", "/Skin 2")) assertEquals(draft, "On your computer", chatCommandHiddenNotice(draft))
        for (draft in listOf("/copy", "/paste", "/browser open", "/new")) assertEquals(draft, "This command works only on a computer.", chatCommandHiddenNotice(draft))
        assertTrue(source("ui/ChatScreen.kt").contains("vm.notice(chatCommandHiddenNotice(visibleText))"))
    }

    @Test fun theCommandOpensTheChatsOwnProfileAndHermesNeverRunsIt() {
        val vm = source("BeaconViewModel.kt")
        val run = vm.substringAfter("fun runSlashCommand(").substringBefore("\n    fun ")
        assertTrue(run, "chatCommandSettingRoute(commandName)" in run)
        // A chat of another profile (a switch still settling) is never answered with the profile in use: it gets the line instead.
        assertTrue(run, "sourceScope?.profile.let { it == null || it == _ui.value.profile }) more(route) else notice(chatCommandProfileNotice(commandName))" in run)
        assertTrue("return" in run.substringAfter("chatCommandProfileNotice(commandName))").substringBefore("}"))
        val operations = source("data/NativeOperations.kt")
        assertTrue(operations, "require(!chatCommandChangesProfile(name, argument)) { chatCommandProfileNotice(name) }" in operations)
    }

    @Test fun toolsStaysRunnableOnASharedGatewayWhileOtherComputerCommandsDoNot() {
        val catalog = org.json.JSONObject("""{
          "pairs": [["/tools", "Manage tools"], ["/skin", "Change theme"]],
          "commands": {"/tools": {"slash_exec": false}, "/skin": {"slash_exec": false}}
        }""")
        val commands = nativeCatalogCommands(catalog, shared = true)
        assertEquals(listOf("tools"), mobileSlashCommands(List(commands.length(), commands::getJSONObject)).map { it.getString("name") })
    }

    // Back skips hand-over routes

    @Test fun backNeverLandsOnAHandOverRoute() {
        for (id in listOf("open-tools", "open-mcp", "add-provider", "provider-default-model")) assertTrue(id, profileSettingRedirect(profileSettingRoute(id)))
        for (id in listOf("personality", "default-model", "rename-profile", "write-description", "auto-speech")) assertFalse(id, profileSettingRedirect(profileSettingRoute(id)))
        assertFalse(profileSettingRedirect(PROVIDERS_PAGE))
    }

    // Rows 462 and 463: Providers & models

    @Test fun providerSearchRowsOpenTheirSettingForTheProfileInUse() {
        assertEquals(listOf(profileSettingRoute("add-provider")), route(462))
        assertEquals(listOf(profileSettingRoute("provider-default-model")), route(463))
        assertTrue(providerDefaultsRoute(route(462).single()))
        assertTrue(providerDefaultsRoute(route(463).single()))
        assertFalse(providerDefaultsRoute(profileSettingRoute("default-model")))
        // The profile page hands both over before anything else, and the hand-over is Providers & models for ui.profile.
        val page = source("ui/NativePhonePreferences.kt").substringAfter("@Composable internal fun NativeProfilesPage(")
        assertTrue(page.lines()[1], "if (providerDefaultsRoute(settingRoute)) { ProviderDefaultsRedirect(vm, settingRoute); return }" in page.lines()[1])
        val redirect = source("ui/NativeProviderDefaults.kt")
        assertTrue(redirect, "vm.openProviderDefaults(ui.profile, sheet = profileSettingId(settingRoute) == \"provider-default-model\")" in redirect)
        val vm = source("BeaconViewModel.kt")
        assertTrue(vm, "openSettingsProfileTool(profile, if (sheet) dev.hermes.android.ui.PROVIDERS_PAGE else dev.hermes.android.ui.ADD_PROVIDER_PAGE)" in vm)
    }

    @Test fun eachProfileKeepsItsOwnProviderAnswers() {
        assertEquals("picker:models", providerModelsKey("default", "default"))
        assertEquals("providers:models:work", providerModelsKey("work", "default"))
        assertNotEquals(providerModelsKey("work", "default"), providerModelsKey("coder", "default"))
    }

    @Test fun theDefaultModelRowNamesTheSavedModel() {
        assertEquals("", providerDefaultModelLabel(null, "Model not set"))
        assertEquals("Model not set", providerDefaultModelLabel("", "Model not set"))
        assertEquals("GPT 5.5", providerDefaultModelLabel("openai/gpt-5-5", "Model not set"))
    }

    @Test fun addAProviderShowsOnlyForThisProfileWithNoModels() {
        val page = source("ui/NativeBotSettings.kt")
        assertTrue(page, "if (!state.loading && state.error.isBlank() && models.isEmpty() && !readOnly)" in page)
        assertTrue(page, "SettingsActionRow(uiText(\"Add a provider\"), { onSettings(bot.profile, ADD_PROVIDER_PAGE) }" in page)
        assertFalse("Set up a provider on your computer" in page)
        // onSettings is openSettingsProfileTool for that same profile.
        assertTrue(source("ui/NativePhonePreferences.kt"), "vm.openSettingsProfileTool(profile, page)" in source("ui/NativePhonePreferences.kt"))
    }

    // Rows 466 and 467: description and rename

    @Test fun describeAutoTakesOnlyTheOverwriteFlag() {
        val path = "/api/profiles/coder/describe-auto"
        assertTrue(NativeOperationPolicy.direct(path, "POST"))
        for (method in listOf("GET", "PUT", "PATCH", "DELETE")) assertFalse(method, NativeOperationPolicy.direct(path, method))
        for (bad in listOf("/api/profiles/Coder/describe-auto", "/api/profiles/coder/describe", "/api/profiles/coder/describe-auto/x", "/api/profiles/../describe-auto")) assertFalse(bad, NativeOperationPolicy.direct(bad, "POST"))
        assertTrue(NativeOperationPolicy.installBodyAllowed(path, json("overwrite" to true)))
        for (bad in listOf(null, JSONObject(), json("overwrite" to "true"), json("overwrite" to true, "profile" to "coder"), json("overwrite" to true, "description" to "x"), json("force" to true)))
            assertFalse(bad.toString(), NativeOperationPolicy.installBodyAllowed(path, bad))
    }

    @Test fun renameIsOnePatchOfOneNewName() {
        assertTrue(NativeOperationPolicy.direct("/api/profiles/coder", "PATCH"))
        assertFalse("Hermes' built-in profile is never renamed from here", NativeOperationPolicy.direct("/api/profiles/default", "PATCH"))
        for (method in listOf("PUT", "POST")) assertFalse(method, NativeOperationPolicy.direct("/api/profiles/coder", method))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/profiles/coder", json("new_name" to "writer")))
        for (bad in listOf(json("new_name" to "Writer"), json("new_name" to "default"), json("new_name" to "writer", "display_name" to "W"), json("name" to "writer"), JSONObject()))
            assertFalse(bad.toString(), NativeOperationPolicy.installBodyAllowed("/api/profiles/coder", bad))
        assertTrue(profileRenamable("coder"))
        assertTrue("the profile in use is renamed too", profileRenamable("work-2_b"))
        for (no in listOf("default", "active", "Coder", "../x", "")) assertFalse(no, profileRenamable(no))
    }

    @Test fun searchOpensTheDescriptionAndRenameRows() {
        assertEquals(listOf(profileSettingRoute("write-description")), route(466))
        assertEquals(listOf(profileSettingRoute("rename-profile")), route(467))
        assertFalse(profileHermesIsMoreSetting("rename-profile"))
        // 457, 458 and 460 stay direct.
        assertEquals(listOf(profileSettingRoute("profile-settings")), route(457))
        assertEquals(listOf(profileSettingRoute("default-model")), route(458))
        assertEquals(setOf(profileSettingRoute("open-tools"), profileSettingRoute("open-mcp")), route(460).toSet())
        assertEquals(setOf("open-tools", "open-mcp"), route(460).mapNotNull(::profileSettingId).toSet())
    }

    @Test fun theVoiceCommandSearchGivesOneResult() {
        val voice = route(459).filter { it == profileSettingRoute("auto-speech") }
        assertEquals(1, voice.size)
        assertFalse(profileSettingRoute("hermes-voice") in route(459))
        // As Settings search shows them: matches, then one row per route and label.
        val shown = settingsMatchingEntries(profileSettingSearchEntries(), "voice command")
        assertEquals(listOf(profileSettingRoute("auto-speech")), shown.map { it.route })
        val aloud = profileSettingSearchEntries().filter { modelSearchMatches(it.label, it.detail, it.keywords, "Always answer aloud") }.distinctBy { it.route to it.label }
        assertEquals(1, aloud.size)
    }

    // Copy

    @Test fun everyFollowupWordIsInAllFifteenOtherLanguages() {
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
        val languages = catalog.keys().asSequence().filter { it != "en" }.toList()
        assertEquals(15, languages.size)
        val words = listOf("Add a provider", "Default model", "Model not set", "Write it for me", "Rename profile", "Restarts this profile", "End the call first", "On your computer",
            DESCRIBE_REFUSED, "Name", "Save", "Cancel", "Defaults", "Always answer aloud", "Voice command setting")
        val missing = languages.flatMap { language -> words.filter { catalog.getJSONObject(language).optString(normalized(it)).isBlank() }.map { "$language \"$it\"" } }
        assertEquals("Untranslated: $missing", emptyList<String>(), missing)
        // The retired footer and link left with their callers.
        val retired = (languages + "en").flatMap { language -> listOf("Set up a provider on your computer", "Profile defaults").filter { catalog.getJSONObject(language).has(normalized(it)) }.map { "$language \"$it\"" } }
        assertEquals(emptyList<String>(), retired)
    }
}
