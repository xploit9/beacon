package dev.hermes.android.uiux.gaps

import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import dev.hermes.android.data.NativeBot
import dev.hermes.android.data.NativeBotSummary
import dev.hermes.android.data.NativeBotsState
import dev.hermes.android.ui.NativeBotSettings
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

/** The Profiles page in the states the other tests skip: a failed list with Retry, and the default-model picker with no models, no match, a saving model and a long catalogue. */
class ProfilesModelEditorGapsUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val work = NativeBot("work", "Work bot", "Route work tasks", "Use the approved work inbox.", "provider-a", "model-a")
    private val profiles = listOf(NativeBotSummary("default", "Default", "Daily help"), NativeBotSummary("work", "Work", ""))
    private class Calls { var refresh = 0; var cancel = 0; var save = 0; var picks = 0; val drafts = mutableListOf<Pair<String, String>>() }

    private fun show(
        initial: NativeBotsState, models: List<Pair<String, String>> = emptyList(), calls: Calls = Calls(),
        onPickModel: ((String, String) -> Unit)? = null,
    ): () -> NativeBotsState {
        var state by mutableStateOf(initial)
        compose.showPage {
            NativeBotSettings(state, {}, {}, {}, { provider, model -> calls.drafts += provider to model; state = state.copy(draftProvider = provider, draftModel = model) },
                { calls.save++; state = state.copy(editing = false) }, { calls.cancel++ }, { _, _ -> }, { calls.refresh++ }, models = models,
                onPickModel = onPickModel?.let { pick -> { provider, model -> calls.picks++; pick(provider, model) } })
        }
        return { state }
    }

    private fun waitForTag(tag: String) = compose.waitUntil(10_000) {
        runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    }

    // The profile list

    @Test fun aFailedListSaysWhyKeepsTheRowsAndRetryReadsAgain() {
        val calls = Calls()
        show(NativeBotsState(profiles = profiles, error = "Synthetic profiles failure"), calls = calls)
        compose.onNodeWithText("Synthetic profiles failure").assertIsDisplayed()
        compose.onNodeWithTag("profile-open:default").assertIsDisplayed()
        compose.onNodeWithTag("profile-retry").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, calls.refresh) }
    }

    @Test fun anEmptyFailedListShowsTheErrorInsteadOfNoProfiles() {
        show(NativeBotsState(error = "Synthetic profiles failure"))
        compose.onNodeWithText("Synthetic profiles failure").assertIsDisplayed()
        compose.onNodeWithText("No profiles").assertDoesNotExist()
        compose.onNodeWithTag("profile-retry").assertIsDisplayed()
    }

    /** A quiet refresh leaves the list tappable; only a save blocks its own row. */
    @Test fun whileTheListReloadsTheRowsStayTappableUnderAThinBar() {
        show(NativeBotsState(profiles = profiles, error = "Synthetic profiles failure", loading = true))
        compose.onNodeWithTag("profile-open:default").assertIsEnabled()
        compose.onNodeWithTag("settings-refreshing").assertExists()
    }

    // The default-model picker

    private val editing = NativeBotsState(selected = work, editing = true, draftProvider = "provider-a", draftModel = "model-a")

    @Test fun withNoModelsThePickerMarksTheSavedModelNotSetUpAndOffersAProvider() {
        show(editing, models = emptyList())
        waitForTag("profile-model-sheet")
        compose.onNodeWithTag("profile-model-sheet").assertIsDisplayed()
        compose.onNodeWithTag("profile-model:unlisted").assertTextContains("Not set up", substring = true).assertIsNotEnabled()
        // Row 462: the page under the sheet links to this profile's providers instead of pointing at the computer.
        compose.onNodeWithTag("profile-add-provider").assertExists()
        compose.onNodeWithText("Set up a provider on your computer").assertDoesNotExist()
        compose.onNodeWithText("No models available").assertDoesNotExist()
    }

    @Test fun aSearchWithNoMatchOffersClearSearchWhichBringsTheModelsBack() {
        show(editing, models = listOf("provider-a" to "model-a", "provider-b" to "model-b"))
        waitForTag("profile-model-sheet")
        compose.onNodeWithTag("profile-model:provider-a:model-a").assertIsDisplayed()
        compose.onNodeWithTag("profile-model:search").performTextReplacement("zzz")
        compose.onNodeWithText("No matching models").assertIsDisplayed()
        compose.onNodeWithTag("profile-model:provider-a:model-a").assertDoesNotExist()
        compose.onNodeWithText("Clear search").performClick()
        compose.onNodeWithText("No matching models").assertDoesNotExist()
        compose.onNodeWithTag("profile-model:provider-a:model-a").assertIsDisplayed()
        compose.onNodeWithTag("profile-model:provider-b:model-b").assertIsDisplayed()
    }

    @Test fun pickingAModelSavesItOnceAndClosesTheSheet() {
        val calls = Calls()
        show(editing, models = listOf("provider-a" to "model-a", "provider-b" to "model-b"), calls = calls)
        waitForTag("profile-model-sheet")
        compose.onNodeWithTag("profile-model:provider-b:model-b").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("profile-model-sheet").fetchSemanticsNodes().isEmpty() }
        compose.runOnIdle {
            assertEquals(listOf("provider-b" to "model-b"), calls.drafts)
            assertEquals(1, calls.save)
            assertEquals(0, calls.cancel)
        }
    }

    @Test fun aPickerCallbackSavesThroughThePickerAndDoesNotUseTheDraftFallback() {
        val calls = Calls()
        val picked = mutableListOf<Pair<String, String>>()
        show(editing, models = listOf("provider-a" to "model-a", "provider-b" to "model-b"), calls = calls,
            onPickModel = { provider, model -> picked += provider to model })
        waitForTag("profile-model-sheet")
        compose.onNodeWithTag("profile-model:provider-b:model-b").performClick()
        compose.runOnIdle {
            assertEquals(listOf("provider-b" to "model-b"), picked)
            assertEquals(1, calls.picks)
            assertEquals(0, calls.save)
            assertTrue(calls.drafts.isEmpty())
        }
    }

    @Test fun whileSavingTheRowsAreOffAndTheThinBarShows() {
        show(editing.copy(draftModel = "model-b", saving = true), models = listOf("provider-a" to "model-a", "provider-b" to "model-b"))
        waitForTag("profile-model-sheet")
        compose.onNodeWithTag("profile-model:provider-a:model-a").assertIsNotEnabled()
        compose.onNodeWithTag("profile-model:provider-b:model-b").assertIsNotEnabled()
        compose.onNodeWithTag("settings-refreshing").assertExists()
    }

    @Test fun editingHasNoRetryEvenWithAnError() {
        show(editing.copy(error = "Synthetic model failure"), models = listOf("provider-a" to "model-a"))
        waitForTag("profile-model-sheet")
        compose.onAllNodesWithText("Synthetic model failure").onFirst().assertExists()
        compose.onNodeWithTag("profile-retry").assertDoesNotExist()
    }

    @Test fun aLongCatalogueShowsEveryModelWithoutTheOldMoreModelsFold() {
        val models = (1..12).map { "provider-a" to "model-$it" }
        show(editing, models = models)
        waitForTag("profile-model-sheet")
        compose.onNodeWithTag("profile-model:list").performScrollToNode(hasTestTag("profile-model:provider-a:model-12"))
        compose.onNodeWithTag("profile-model:provider-a:model-12").assertExists()
    }
}
