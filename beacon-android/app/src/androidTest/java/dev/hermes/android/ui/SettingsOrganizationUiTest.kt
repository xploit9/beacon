package dev.hermes.android.ui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.dp
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.BeaconTheme
import dev.hermes.android.core.json
import dev.hermes.android.data.NativeHermesSettingsState
import dev.hermes.android.phone.PhoneAccess
import dev.hermes.android.uiux.gaps.dataFlow
import dev.hermes.android.uiux.gaps.openSyntheticChat
import dev.hermes.android.uiux.gaps.showPage
import dev.hermes.android.uiux.gaps.withClientlessVm
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Row 472 Compose proof: link semantics, canonical search, one live control, and Settings-hosted Projects/Files. */
class SettingsOrganizationUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private fun role(value: Role) = SemanticsMatcher.expectValue(SemanticsProperties.Role, value)
    private fun clickLabel(tag: String) =
        compose.onNodeWithTag(tag).fetchSemanticsNode().config[SemanticsActions.OnClick].label
    private fun searchResult(text: String) =
        compose.onNode(hasText(text) and hasAnyAncestor(hasTestTag("settings-results")))
    private fun searchResultsWithText(text: String) =
        compose.onAllNodes(hasText(text) and hasAnyAncestor(hasTestTag("settings-results")))

    private fun showMore(vm: dev.hermes.android.BeaconViewModel) = compose.setContent {
        BeaconTheme(dark = true) {
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { MoreScreen(vm) }
        }
    }

    private fun showMoreAt(vm: dev.hermes.android.BeaconViewModel, widthDp: Float = 360f, heightDp: Float = 740f) = compose.setContent {
        CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(widthDp, heightDp)) {
            BeaconTheme(dark = true) {
                Surface(Modifier.requiredSize(widthDp.dp, heightDp.dp), color = MaterialTheme.colorScheme.background) { MoreScreen(vm) }
            }
        }
    }

    private fun writers() = ProfileHermesWriters(
        set = { _, _ -> }, model = ProfileHermesModelActions({ _, _, _ -> }, { _, _ -> }), reset = { done -> done(true) }, reload = {},
    )

    private fun hermes(profile: String, settings: org.json.JSONObject, status: Int? = null, key: String = "") =
        ProfileHermesUiSession(null, NativeHermesSettingsState(profile = profile, settings = settings, loaded = true, errorStatus = status, errorKey = key), emptyList(), true)

    private fun assertHubStructure(language: String) {
        val direction = if (language == "ar") androidx.compose.ui.unit.LayoutDirection.Rtl else androidx.compose.ui.unit.LayoutDirection.Ltr
        compose.showPage { NativeLocalization(language) {
            CompositionLocalProvider(androidx.compose.ui.platform.LocalLayoutDirection provides direction) { SettingsOverview(emptyMap(), {}) }
        } }
        if (language == "ar") compose.waitUntil(10_000) { compose.onAllNodesWithText("المعرفة").fetchSemanticsNodes().isNotEmpty() }
        val sectionPositions = settingsHubSections.keys.map { compose.onNodeWithTag("settings-group:$it").fetchSemanticsNode().positionInRoot.y }
        assertEquals(sectionPositions.sorted(), sectionPositions)
        for (name in settingsHubSections.getValue("Server")) {
            val tag = if (name == "Connection") "settings-connection" else "settings-row:$name"
            compose.onAllNodesWithTag(tag).assertCountEquals(0)
        }
        compose.onNodeWithTag("settings-overview").performScrollToNode(hasTestTag("settings-server-toggle"))
        compose.onNodeWithTag("settings-server-toggle").performClick()
        val compatibility = mapOf("Connection" to "settings-connection", "Chat" to "settings-row:Settings", "Voice & calls" to "settings-row:Beacon", "Notifications & Keep connected" to "settings-row:Notifications")
        settingsHubRoutes.forEach { name -> compose.onNodeWithTag(compatibility[name] ?: "settings-row:$name").assertExists() }
        assertEquals(27, settingsHubRoutes.size)
    }

    @Test fun hubOrderAndRowsInEnglish() = assertHubStructure("en")
    @Test fun hubOrderAndRowsInArabic() = assertHubStructure("ar")

    @Test fun searchOldWordsOpensTheirNewHomes() {
        val opened = mutableListOf<String>()
        compose.showPage { SettingsOverview(emptyMap(), { opened += it }) }
        mapOf("approvals" to "Approvals", "trust" to "Approvals", "ask before" to "Approvals", "pairing" to "Who can message", "someone new wants to talk" to "Who can message", "checkpoint" to "Session checkpoints", "provider" to "Providers & models", "memory" to "Memory", "usage" to "Usage", "health" to "System", "server updates" to "System", "connection doctor" to "Connection").forEach { (word, route) ->
            compose.onNodeWithTag("settings-search").performTextReplacement(word)
            compose.onNodeWithTag("settings-row:$route").performClick()
            assertEquals(settingsRoute(route), opened.last())
        }
    }

    @Test fun oldSavedRoutesOpenTheirNewHomes() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.tab("More") }
        showMoreAt(vm)
        compose.runOnIdle { vm.more("Trust") }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("profile-approvals").fetchSemanticsNodes().isNotEmpty() }
        mapOf("Health" to "System", "Server updates" to "System", "category:Server" to "System", "category:Profiles & model" to "Profiles", "category:Tools & MCP" to "Tools & commands").forEach { (old, home) ->
            compose.runOnIdle { vm.more(old) }
            compose.waitUntil(5_000) { compose.onAllNodesWithText(home).fetchSemanticsNodes().isNotEmpty() }
        }
    }

    /** 158: the check is a page of its own, so Back leaves it one step at a time wherever it was opened from. */
    @Test fun theConnectionCheckReturnsToThePageThatOpenedIt() = withClientlessVm(compose) { vm ->
        fun shown(tag: String) = compose.waitUntil(5_000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        compose.runOnIdle { vm.tab("More"); vm.more("Connection") }
        showMoreAt(vm)
        shown("settings-connection-page")
        compose.onNodeWithTag("settings-connection-page").performScrollToNode(hasTestTag("connection-doctor-open"))
        compose.onNodeWithTag("connection-doctor-open").performClick()
        shown("connection-doctor-page")
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        shown("settings-connection-page")
        assertEquals("Connection", vm.ui.value.morePage)
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitUntil(5_000) { vm.ui.value.morePage.isBlank() }
    }

    @Test fun navRowsAreButtonsThatAnnounceOpeningAPage() {
        var opened = 0
        compose.showPage {
            SettingsNavRow(uiText("Phone actions"), { opened++ }, value = "Always ask", testTag = "link-row")
        }
        val row = compose.onNodeWithTag("link-row")
        row.assert(role(Role.Button)).assertTextContains("Phone actions").assertTextContains("Always ask")
        assertEquals("Open page", clickLabel("link-row"))
        row.performClick()
        assertEquals(1, opened)
    }

    @Test fun generalSearchKeepsOneLiveToggleAndOpensTheOwningPage() {
        val opened = mutableListOf<String>()
        compose.showPage {
            SettingsOverview(
                emptyMap(), { opened += it }, entries = generalSettingsSearchEntries(),
                toggles = listOf(SettingsSearchToggle("Show message text", "alert_message_text", true)),
            )
        }
        compose.onNodeWithTag("settings-search").performTextInput("Show message text")
        searchResultsWithText("Show message text").assertCountEquals(1)
        compose.onNodeWithTag("settings-result:alert_message_text").assert(role(Role.Switch))

        compose.onNodeWithTag("settings-search").performTextReplacement("Hermes commands")
        searchResult("Hermes commands").assert(role(Role.Button)).assertTextContains("Profile settings").performClick()
        assertEquals(profileSettingRoute("profile-settings"), opened.last())
    }

    @Test fun canonicalSearchShowsOneMemoryAndOneFileBackupsDestination() {
        val opened = mutableListOf<String>()
        compose.showPage {
            SettingsOverview(emptyMap(), { opened += it }, entries = profileSettingSearchEntries())
        }
        compose.onNodeWithTag("settings-search").performTextInput("Remember notes")
        searchResultsWithText("Remember notes").assertCountEquals(1)
        searchResult("Remember notes").assert(role(Role.Button)).assertTextContains("Memory").performClick()
        assertEquals("Memory", opened.last())

        compose.onNodeWithTag("settings-search").performTextReplacement("Save file versions")
        searchResultsWithText("Save file versions").assertCountEquals(1)
        searchResult("Save file versions").assert(role(Role.Button)).assertTextContains("Earlier versions").performClick()
        assertEquals("Session checkpoints", opened.last())
    }

    @Test fun assistantPhoneActionsLinkOpensTheLiveControlOnPhoneAccess() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.tab("More"); vm.more("Assistant") }
        showMore(vm)
        compose.waitUntil(10_000) { compose.onAllNodes(hasScrollToNodeAction()).fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodes(hasScrollToNodeAction()).onFirst().performScrollToNode(hasTestTag("assistant-phone-actions"))
        val row = compose.onNodeWithTag("assistant-phone-actions")
        row.assert(role(Role.Button)).assertTextContains("Phone actions").assertTextContains(approvalChoiceLabel(PhoneAccess.approvalChoice(compose.activity)))
        assertEquals("Open page", clickLabel("assistant-phone-actions"))
        compose.onAllNodesWithTag("approval-choice").assertCountEquals(0)
        row.performClick()
        compose.waitUntil(5_000) { vm.ui.value.morePage == "Phone access" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("approval-choice").fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun voicePhoneActionsLinkOpensPhoneAccess() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.tab("More"); vm.more("Beacon") }
        showMore(vm)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("voice-phone-actions").fetchSemanticsNodes().isNotEmpty() }
        val row = compose.onNodeWithTag("voice-phone-actions").performScrollTo()
        row.assert(role(Role.Button)).assertTextContains("Phone actions").assertTextContains(approvalChoiceLabel(PhoneAccess.approvalChoice(compose.activity)))
        assertEquals("Open page", clickLabel("voice-phone-actions"))
        row.performClick()
        compose.waitUntil(5_000) { vm.ui.value.morePage == "Phone access" }
    }

    @Test fun memoryPageOwnsRememberAboutYouAsALiveSwitch() {
        val changed = mutableListOf<Pair<String, Any?>>()
        val state = NativeHermesSettingsState(
            profile = "work", loaded = true,
            settings = json(
                "memory.memory_enabled" to true, "memory.user_profile_enabled" to false,
                "memory.write_approval" to false, "skills.write_approval" to false,
            ),
        )
        compose.showPage {
            NativeMemoryPageSettingsContent(state, onSet = { key, value -> changed += key to value })
        }
        val row = compose.onNodeWithTag("profile-hermes:remember-about-you")
        row.assert(role(Role.Switch)).assertTextContains("Remember about you").assertIsOff().performClick()
        assertEquals(listOf("memory.user_profile_enabled" to true), changed)
    }

    @Test fun profileMemoryLinksKeepTheViewedProfileAndShowManagedValues() {
        val calls = mutableListOf<Pair<String, String>>()
        compose.showPage {
            ProfileHermesMemoryContent(
                hermes("coder", json("memory.memory_enabled" to false, "memory.user_profile_enabled" to true)),
                writers(), { profile, page -> calls += profile to page },
            )
        }
        compose.onNodeWithTag("profile-hermes:remember-notes").assert(role(Role.Button)).assertTextContains("Off").performClick()
        compose.onNodeWithTag("profile-hermes:remember-about-you").assert(role(Role.Button)).assertTextContains("On").performClick()
        assertEquals(listOf("coder" to "Memory", "coder" to "Memory"), calls)
    }

    @Test fun managedProfileMemoryLinksSaySetByYourAdminAndStillOpenMemory() {
        val calls = mutableListOf<Pair<String, String>>()
        compose.showPage {
            ProfileHermesMemoryContent(
                hermes("coder", json("memory.memory_enabled" to true, "memory.user_profile_enabled" to true), 409, "memory.memory_enabled"),
                writers(), { profile, page -> calls += profile to page },
            )
        }
        for (id in listOf("remember-notes", "remember-about-you")) {
            compose.onNodeWithTag("profile-hermes:$id").assert(role(Role.Button)).assertTextContains("Set by your admin").performClick()
        }
        assertEquals(listOf("coder" to "Memory", "coder" to "Memory"), calls)
    }

    @Test fun profileMoreDuplicateRowsLinkToMemoryAndFileBackupsForTheViewedProfile() {
        val calls = mutableListOf<Pair<String, String>>()
        val session = hermes("coder", json("memory.write_approval" to true, "skills.write_approval" to false, "checkpoints.enabled" to true))
        compose.showPage {
            ProfileHermesMoreContent(session, writers(), null) { profile, page -> calls += profile to page }
        }
        val list = compose.onNodeWithTag("profile-hermes-more")
        list.performScrollToNode(hasTestTag("profile-hermes:advanced"))
        val advanced = compose.onNodeWithTag("profile-hermes:advanced")
        advanced.assert(role(Role.Button))
        assertEquals("Collapsed", advanced.fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        assertEquals("Expand", clickLabel("profile-hermes:advanced"))
        for ((id, value) in listOf("notes-approval" to "On", "skills-approval" to "Off", "save-file-versions" to "On")) {
            list.performScrollToNode(hasTestTag("profile-hermes:$id"))
            compose.onNodeWithTag("profile-hermes:$id").assert(role(Role.Button)).assertTextContains(value).performClick()
        }
        assertEquals(listOf("coder" to "Memory", "coder" to "Memory", "coder" to "Session checkpoints"), calls)
    }

    @Test fun projectsAndFilesSettingsRoutesBackToTheHub() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            // An offline restored owner keeps the seeded saved copies when the page's own early read runs.
            vm.openSyntheticChat("offline-chat", scoped = true)
            vm.dataFlow.update {
                it + mapOf(
                    "native-projects" to json("projects" to JSONArray()),
                    "files" to json("path" to "", "entries" to JSONArray()),
                )
            }
            vm.tab("More"); vm.more("Projects")
        }
        showMore(vm)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("projects-screen").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Back").assertExists().performClick()
        compose.waitUntil(5_000) { vm.ui.value.morePage.isBlank() }

        compose.runOnIdle { vm.more("Files") }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("files-content").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Back").assertExists().performClick()
        compose.waitUntil(5_000) { vm.ui.value.morePage.isBlank() }
        assertFalse("An arbitrary saved folder cannot stand in for Files", savedPageHasCopy("Files", mapOf("files" to json("path" to ""))))
    }

    @Test fun searchForLockBeaconShowsThePrivacyPageOnce() {
        val opened = mutableListOf<String>()
        compose.showPage {
            SettingsOverview(emptyMap(), { opened += it }, entries = profileSettingSearchEntries() + generalSettingsSearchEntries())
        }
        compose.onNodeWithTag("settings-search").performTextInput("Lock Beacon")
        // The page row and the catalog link both say Lock Beacon and open Privacy; only one row remains.
        searchResultsWithText("Lock Beacon").assertCountEquals(1)
        searchResult("Lock Beacon").assert(role(Role.Button)).assertTextContains("Privacy").performClick()
        assertEquals(listOf("Privacy"), opened)
    }

    @Test fun filesInsideUnfoldedSettingsUsesOnePaneAndTheFullWidthRouteStillSplits() = withClientlessVm(compose) { vm ->
        val standalone = mutableStateOf(false)
        compose.runOnIdle {
            vm.openSyntheticChat("offline-chat", scoped = true)
            vm.dataFlow.update { it + mapOf("files" to json("path" to "", "entries" to JSONArray())) }
            vm.tab("More"); vm.more("Files")
        }
        compose.setContent {
            CompositionLocalProvider(LocalWindowInfo provides testWindowInfo(740f, 900f)) {
                BeaconTheme(dark = true) {
                    Surface(Modifier.requiredSize(740.dp, 900.dp), color = MaterialTheme.colorScheme.background) {
                        if (standalone.value) SpacesScreen(vm) else MoreScreen(vm)
                    }
                }
            }
        }
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("files-content").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("settings-wide-detail").assertExists()
        // Inside the unfolded Settings detail the list takes the whole pane instead of leaving a strip for the editor.
        compose.onAllNodesWithText("Open a file").assertCountEquals(0)
        compose.onNodeWithTag("files-content").assertIsDisplayed()
        compose.runOnIdle { standalone.value = true }
        compose.waitForIdle()
        // The standalone Files route keeps its list and editor side by side.
        compose.onNodeWithText("Open a file").assertExists()
        compose.onNodeWithTag("files-content").assertIsDisplayed()
    }

    @Test fun serverAddressRowAnnouncesTheInlineEditItToggles() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.tab("More"); vm.more("Connection") }
        showMoreAt(vm)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("settings-connection-page").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("settings-connection-page").performScrollToNode(hasTestTag("connection-server-row"))
        assertEquals("Edit", clickLabel("connection-server-row"))
        compose.onNodeWithTag("connection-server-row").performClick()
        compose.waitForIdle()
        assertEquals("Close", clickLabel("connection-server-row"))
    }

    @Test fun advancedStaysOpenAfterBackFromFilesOnAPhone() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            vm.openSyntheticChat("offline-chat", scoped = true)
            vm.dataFlow.update { it + mapOf("files" to json("path" to "", "entries" to JSONArray())) }
            vm.tab("More")
        }
        showMoreAt(vm)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("settings-overview").fetchSemanticsNodes().isNotEmpty() }
        compose.onAllNodesWithTag("settings-wide-list").assertCountEquals(0)
        compose.onNodeWithTag("settings-overview").performScrollToNode(hasTestTag("settings-server-toggle"))
        compose.onNodeWithTag("settings-server-toggle").performClick()
        compose.waitForIdle()
        compose.onNodeWithTag("settings-overview").performScrollToNode(hasTestTag("settings-row:Files"))
        compose.onNodeWithTag("settings-row:Files").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("files-content").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Back").assertExists().performClick()
        compose.waitUntil(5_000) { vm.ui.value.morePage.isBlank() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-overview").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("settings-overview").performScrollToNode(hasTestTag("settings-server-toggle"))
        assertEquals("Expanded", compose.onNodeWithTag("settings-server-toggle").fetchSemanticsNode().config[SemanticsProperties.StateDescription])
        compose.onNodeWithTag("settings-overview").performScrollToNode(hasTestTag("settings-row:Terminal"))
        compose.onNodeWithTag("settings-row:Terminal").assertExists()
    }

    @Test fun searchingSignOutOpensItsRowAndBackKeepsTheSearch() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.tab("More") }
        showMoreAt(vm)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("settings-search").performTextInput("Sign out")
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("Sign out") and hasAnyAncestor(hasTestTag("settings-results")) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(hasText("Sign out") and hasAnyAncestor(hasTestTag("settings-results")) and hasClickAction()).onFirst().performClick()
        compose.waitUntil(5_000) { vm.ui.value.morePage == "Connection" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("connection-sign-out").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithTag("connection-sign-out").assertIsDisplayed(); true }.getOrDefault(false) }
        compose.onNodeWithTag("connection-sign-out").assertIsDisplayed().assertTextContains("Sign out")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntil(5_000) { vm.ui.value.morePage.isBlank() }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("settings-search").assertTextContains("Sign out")
    }

    @Test fun searchingBackgroundUseOpensItsNotificationsRow() = withClientlessVm(compose) { vm ->
        compose.runOnIdle {
            // Offline the page opens from its saved copy.
            vm.dataFlow.update { it + mapOf("history-retention:saved" to json("days" to 0)) }
            vm.tab("More")
        }
        showMoreAt(vm)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("settings-search").performTextInput("Background use")
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("Background use") and hasAnyAncestor(hasTestTag("settings-results")) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(hasText("Background use") and hasAnyAncestor(hasTestTag("settings-results")) and hasClickAction()).onFirst().performClick()
        compose.waitUntil(5_000) { vm.ui.value.morePage == "Notifications" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("notification-background-use").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithTag("notification-background-use").assertIsDisplayed(); true }.getOrDefault(false) }
        compose.onNodeWithTag("notification-background-use").assertIsDisplayed().assertTextContains("Background use", substring = true)
    }

    @Test fun aPageHitOpensItsPageAtTheTop() = withClientlessVm(compose) { vm ->
        compose.runOnIdle { vm.tab("More") }
        showMoreAt(vm)
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("settings-search").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithTag("settings-search").performTextInput("About & licenses")
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText("About & licenses") and hasAnyAncestor(hasTestTag("settings-results")) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(hasText("About & licenses") and hasAnyAncestor(hasTestTag("settings-results")) and hasClickAction()).onFirst().performClick()
        compose.waitUntil(5_000) { vm.ui.value.morePage == "Licenses" }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("licenses-page").fetchSemanticsNodes().isNotEmpty() }
        compose.waitUntil(5_000) { runCatching { compose.onNodeWithTag("license-hero", useUnmergedTree = true).assertIsDisplayed(); true }.getOrDefault(false) }
        compose.onNodeWithTag("license-hero", useUnmergedTree = true).assertIsDisplayed()
        compose.runOnIdle { assertTrue(vm.settingsLookedFor == null) }
    }
}
