package dev.hermes.android.uiux.hermes

import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import dev.hermes.android.data.NativeBot
import dev.hermes.android.data.NativeBotSummary
import dev.hermes.android.data.NativeBotsState
import dev.hermes.android.ui.NativeBotSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** The Profiles page on its own: rows, the profile hero, the default-model editor and the single Delete entry. */
class HermesSettingsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val work = NativeBot("work", "Work bot", "Route work tasks", "Use the approved work inbox.", "custom", "old")
    private val profiles = listOf(NativeBotSummary("default", "Default", "Daily help"), NativeBotSummary("work", "Work", ""))

    private fun waitForTag(tag: String) = compose.waitUntil(10_000) {
        runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    }

    @Test fun profilesAreTappableRowsWithAnActivePillAndNoButtonsPerRow() {
        var opened = ""
        var created = false
        compose.setContent {
            MaterialTheme {
                NativeBotSettings(NativeBotsState(profiles = profiles), { opened = it }, {}, {}, { _, _ -> }, {}, {}, { _, _ -> }, {},
                    onNewProfile = { created = true }, canDelete = { true }, activeProfile = "default", approvals = { Text("approvals slot") })
            }
        }
        compose.onNodeWithText("approvals slot").assertIsDisplayed()
        compose.onNodeWithText("Your profiles").assertIsDisplayed()
        // The page header is the only "Profiles" on a Settings page.
        compose.onAllNodesWithText("Profiles").assertCountEquals(0)
        compose.onNodeWithText("View profile").assertDoesNotExist()
        compose.onNodeWithText("Delete profile").assertDoesNotExist()
        compose.onAllNodesWithText("Active").assertCountEquals(1)
        compose.onNodeWithText("Daily help").assertIsDisplayed()
        // A profile with no description shows only its name (UX-48): "No purpose" read as a judgement.
        compose.onNodeWithText("No purpose").assertDoesNotExist()
        compose.onNodeWithTag("profile-open:default").assertHasClickAction().assertHeightIsAtLeast(48.dp)
        compose.onNodeWithTag("profile-open:work").performScrollTo().performClick()
        assertEquals("work", opened)
        compose.onNodeWithTag("new-profile").assertHeightIsAtLeast(48.dp).performClick()
        assertTrue(created)
    }

    @Test fun anEmptyListSaysSoInOneLineWithRefresh() {
        var refreshed = false
        compose.setContent { MaterialTheme { NativeBotSettings(NativeBotsState(), {}, {}, {}, { _, _ -> }, {}, {}, { _, _ -> }, { refreshed = true }) } }
        compose.onNodeWithText("No profiles").assertIsDisplayed()
        compose.onNodeWithText("Refresh").performClick()
        assertTrue(refreshed)
    }

    @Test fun firstLoadShowsPlaceholdersAndALaterRefreshKeepsTheRowsUnderAThinBar() {
        var state by mutableStateOf(NativeBotsState(loading = true))
        compose.setContent { MaterialTheme { NativeBotSettings(state, {}, {}, {}, { _, _ -> }, {}, {}, { _, _ -> }, {}) } }
        compose.onNodeWithTag("settings-skeleton").assertIsDisplayed()
        compose.runOnIdle { state = NativeBotsState(profiles = profiles, loading = true) }
        compose.onNodeWithTag("settings-skeleton").assertDoesNotExist()
        compose.onNodeWithTag("profile-open:default").assertIsDisplayed()
        compose.onNodeWithTag("settings-refreshing").assertExists()
        compose.runOnIdle { state = state.copy(loading = false) }
        compose.onNodeWithTag("settings-refreshing").assertDoesNotExist()
        compose.onNodeWithTag("profile-open:default").assertIsEnabled()
    }

    @Test fun aProfileOpensWithAHeroAndShortcutsAndHasOneDeleteEntryAtTheEnd() {
        val shortcuts = mutableListOf<Pair<String, String>>()
        var deleted = ""
        compose.setContent {
            MaterialTheme {
                NativeBotSettings(NativeBotsState(selected = work), {}, {}, {}, { _, _ -> }, {}, {}, { profile, page -> shortcuts += profile to page }, {},
                    profileLabel = { "Work profile" }, canDelete = { it == "work" }, onDelete = { deleted = it }, activeProfile = "work", approvals = { Text("approvals slot") })
            }
        }
        compose.onNodeWithTag("profile-hero").assertIsDisplayed()
        compose.onNodeWithText("Work profile").assertIsDisplayed()
        // The description is shown once, in its editable row (owner, 4 Nov 2026).
        compose.onNodeWithTag("profile-description").performScrollTo().assertTextContains("Route work tasks")
        compose.onAllNodesWithText("Route work tasks").assertCountEquals(1)
        val hero = compose.onNodeWithTag("profile-hero").fetchSemanticsNode().boundsInRoot.top
        assertTrue("Approvals sit right under the hero", hero < compose.onNodeWithText("approvals slot").fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Skills for this profile").assertDoesNotExist()
        compose.onNodeWithTag("profile-skills").performScrollTo().performClick()
        compose.onNodeWithTag("profile-memory").performScrollTo().performClick()
        compose.onNodeWithTag("profile-tools").performScrollTo().performClick()
        compose.onNodeWithTag("profile-mcp").performScrollTo().performClick()
        assertEquals(listOf("work" to "Skills", "work" to "Memory", "work" to "Tools & commands", "work" to "MCP servers"), shortcuts)
        compose.onAllNodesWithText("Profiles & model").assertCountEquals(0)
        compose.onNodeWithTag("profiles-list").performScrollToNode(hasTestTag("delete-profile:work"))
        compose.onNodeWithTag("delete-profile:work").assertHeightIsAtLeast(48.dp).performClick()
        assertEquals("work", deleted)
        compose.onAllNodesWithText("Delete profile").assertCountEquals(1)
    }

    /** Owner, 4 Nov 2026: the instructions are a plain preview that opens the editor, and the description is editable too. */
    @Test fun instructionsAndDescriptionAreRowsThatOpenTheirEditors() {
        var instructions = 0; var description = 0
        val marked = work.copy(soul = "<!-- beacon-identity:start -->\nCurrent identity.\n<!-- beacon-identity:end -->\n# Use the approved work inbox.")
        compose.setContent { MaterialTheme { NativeBotSettings(NativeBotsState(selected = marked), {}, {}, {}, { _, _ -> }, {}, {}, { _, _ -> }, {},
            onEditDescription = { description++ }, onEditInstructions = { instructions++ }) } }
        // Beacon's markers are never shown; the first words are.
        compose.onNodeWithTag("profile-instructions").performScrollTo().assertTextContains("Current identity.").performClick()
        compose.onAllNodesWithText("beacon-identity", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("Full screen").assertCountEquals(0)
        compose.onNodeWithTag("profile-description").performScrollTo().performClick()
        compose.runOnIdle { assertEquals(1, instructions); assertEquals(1, description) }
    }

    @Test fun theDefaultModelSheetUsesTheChatPickerAndSavesOnTap() {
        val picked = mutableListOf<Pair<String, String>>()
        compose.setContent {
            var state by remember { mutableStateOf(NativeBotsState(selected = work)) }
            MaterialTheme {
                NativeBotSettings(state, {}, {}, { state = state.copy(editing = true) }, { _, _ -> }, {},
                    { state = state.copy(editing = false) }, { _, _ -> }, {}, models = listOf("custom" to "listed-model", "other" to "another-model"),
                    onPickModel = { provider, model -> picked += provider to model })
            }
        }
        waitForTag("profile-model")
        compose.onNodeWithTag("profiles-list").performScrollToNode(hasTestTag("profile-model"))
        compose.onNodeWithTag("profile-model").performClick()
        waitForTag("profile-model-sheet")
        compose.onNodeWithTag("profile-model-sheet").assertIsDisplayed()
        compose.onNodeWithTag("profile-model:custom:listed-model").performClick()
        assertEquals(listOf("custom" to "listed-model"), picked)
    }

    @Test fun aSavedModelNoLongerListedStaysFirstMarkedNotSetUp() {
        compose.setContent {
            MaterialTheme { NativeBotSettings(NativeBotsState(selected = work, editing = true), {}, {}, {}, { _, _ -> }, {}, {}, { _, _ -> }, {}, models = listOf("custom" to "listed-model")) }
        }
        waitForTag("profile-model:unlisted")
        compose.onNodeWithTag("profile-model:unlisted").assertTextContains("Not set up", substring = true)
        compose.onNodeWithTag("profile-model:custom:listed-model").assertIsDisplayed()
    }

    @Test fun anErrorShowsWithRetryOnlyWhenReloadingIsSafe() {
        var refreshed = 0
        var state by mutableStateOf(NativeBotsState(selected = work, error = "Model changed elsewhere. Review before saving."))
        compose.setContent { MaterialTheme { NativeBotSettings(state, {}, {}, {}, { _, _ -> }, {}, {}, { _, _ -> }, { refreshed++ }) } }
        compose.onNodeWithText("Model changed elsewhere. Review before saving.").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("profile-retry").performScrollTo().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(1, refreshed)
        compose.runOnIdle { state = state.copy(editing = true, draftProvider = "custom", draftModel = "old") }
        compose.onAllNodesWithText("Model changed elsewhere. Review before saving.").onFirst().assertExists()
        compose.onNodeWithTag("profile-retry").assertDoesNotExist()
    }
}
