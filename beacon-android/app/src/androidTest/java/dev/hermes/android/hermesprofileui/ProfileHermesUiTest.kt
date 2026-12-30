package dev.hermes.android.hermesprofileui

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import dev.hermes.android.data.NativeBot
import dev.hermes.android.data.NativeBotsState
import dev.hermes.android.data.NativeHermesSettingsState
import dev.hermes.android.ui.NativeBotSettings
import dev.hermes.android.ui.ProfileHermesBehaviorContent
import dev.hermes.android.ui.ProfileHermesHelperEffortSheet
import dev.hermes.android.ui.ProfileHermesLearningSheet
import dev.hermes.android.ui.ProfileHermesMemoryContent
import dev.hermes.android.ui.ProfileHermesModelActions
import dev.hermes.android.ui.ProfileHermesModelPickerSheet
import dev.hermes.android.ui.ProfileHermesModelsContent
import dev.hermes.android.ui.ProfileHermesMoreContent
import dev.hermes.android.ui.ProfileHermesMoreGroups
import dev.hermes.android.ui.ProfileHermesRareSpecs
import dev.hermes.android.ui.ProfileHermesSettingRow
import dev.hermes.android.ui.ProfileHermesSettingSheet
import dev.hermes.android.ui.ProfileHermesUiSession
import dev.hermes.android.ui.ProfileHermesUsefulSpecs
import dev.hermes.android.ui.ProfileHermesWriters
import dev.hermes.android.ui.SettingsOverview
import dev.hermes.android.ui.profileHermesSpec
import dev.hermes.android.ui.profileHermesModelBinding
import dev.hermes.android.ui.profileHelperTasks
import dev.hermes.android.ui.profileHelperTaskLabel
import dev.hermes.android.ui.profileHermesSupportsEffort
import dev.hermes.android.ui.profileModelCatalogFromOptions
import dev.hermes.android.ui.profileModelDisplay
import dev.hermes.android.ui.profileSettingRoute
import dev.hermes.android.ui.profileSettingSearchEntries
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class ProfileHermesUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val work = NativeBot("work", "Work bot", "Route work tasks", "Use the approved work inbox.", "custom", "old")

    private fun writers(onSet: (String, Any?) -> Unit = { _, _ -> }) = ProfileHermesWriters(
        set = onSet,
        model = ProfileHermesModelActions(
            pick = { _, _, _ -> }, effort = { _, _ -> },
        ),
        reset = { done -> done(true) }, reload = {},
    )

    private fun ui(settings: JSONObject, state: NativeHermesSettingsState = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true), groups: List<JSONObject> = emptyList()) =
        ProfileHermesUiSession(null, state, groups, catalogLoaded = true)

    private fun waitForTag(tag: String) = compose.waitUntil(10_000) {
        runCatching { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }.getOrDefault(false)
    }

    @Test fun profileKeepsOneMoreRowAndOpensToolsAndMcpForThisProfile() {
        val shortcuts = mutableListOf<Pair<String, String>>()
        compose.setContent {
            MaterialTheme {
                NativeBotSettings(NativeBotsState(selected = work), {}, {}, {}, { _, _ -> }, {}, {}, { profile, page -> shortcuts += profile to page }, {},
                    // 460: the row carries the profile it edits, not the one this chat is signed in as.
                    activeProfile = "default", hermesModels = { Text("hermes models slot") }, hermesMore = { Text("one more row") })
            }
        }
        compose.onNodeWithTag("profiles-list").performScrollToNode(hasText("hermes models slot"))
        compose.onNodeWithText("hermes models slot").assertIsDisplayed()
        compose.onNodeWithTag("profiles-list").performScrollToNode(hasTestTag("profile-tools"))
        compose.onNodeWithTag("profile-tools").performClick()
        compose.onNodeWithTag("profiles-list").performScrollToNode(hasTestTag("profile-mcp"))
        compose.onNodeWithTag("profile-mcp").performClick()
        compose.onNodeWithTag("profiles-list").performScrollToNode(hasText("one more row"))
        compose.onNodeWithText("one more row").assertIsDisplayed()
        assertEquals(listOf("work" to "Tools & commands", "work" to "MCP servers"), shortcuts)
    }

    @Test fun theApprovalsPageHoldsApprovalsAlone() {
        compose.setContent {
            MaterialTheme {
                NativeBotSettings(NativeBotsState(selected = work), {}, {}, {}, { _, _ -> }, {}, {}, { _, _ -> }, {}, activeProfile = "work",
                    approvals = { Text("approvals slot") }, hermesModels = { Text("hermes models slot") }, hermesMore = { Text("one more row") }, focusSetting = "approvals")
            }
        }
        compose.onNodeWithTag("profile-hero").assertIsDisplayed()
        compose.onNodeWithText("approvals slot").assertIsDisplayed()
        compose.onNodeWithText("one more row").assertIsDisplayed()
        listOf("profile-model", "profile-description", "profile-tools").forEach { compose.onNodeWithTag(it).assertDoesNotExist() }
        compose.onNodeWithText("hermes models slot").assertDoesNotExist()
    }

    @Test fun oneTapSavesTheDefaultModelOnce() {
        var state by mutableStateOf(NativeBotsState(selected = work))
        val picks = mutableListOf<Pair<String, String>>()
        compose.setContent {
            MaterialTheme {
                NativeBotSettings(state, {}, {}, { state = state.copy(editing = true) }, { _, _ -> }, {}, { state = state.copy(editing = false) }, { _, _ -> }, {},
                    models = listOf("custom" to "listed-model"), onPickModel = { provider, model -> picks += provider to model })
            }
        }
        waitForTag("profile-model")
        compose.onNodeWithTag("profiles-list").performScrollToNode(hasTestTag("profile-model"))
        compose.onNodeWithTag("profile-model").performClick()
        waitForTag("profile-model-sheet")
        compose.onNodeWithTag("profile-model-sheet").assertIsDisplayed()
        compose.onNodeWithTag("profile-model:custom:listed-model").performClick()
        assertEquals(listOf("custom" to "listed-model"), picks)
    }

    @Test fun aSavedModelMissingFromTheCatalogueStaysFirstMarkedNotSetUp() {
        var state by mutableStateOf(NativeBotsState(selected = work, editing = true))
        compose.setContent {
            MaterialTheme { NativeBotSettings(state, {}, {}, {}, { _, _ -> }, {}, {}, { _, _ -> }, {}, models = listOf("custom" to "listed-model")) }
        }
        waitForTag("profile-model:unlisted")
        compose.onNodeWithTag("profile-model:unlisted").assertTextContains("Not set up", substring = true)
        compose.onNodeWithTag("profile-model:custom:listed-model").assertIsDisplayed()
    }

    @Test fun managedConfigDimsTheRowWithSetByYourAdmin() {
        val settings = JSONObject().put("security.redact_secrets", true)
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true, errorKey = "security.redact_secrets", errorStatus = 409, errorDetail = "Managed by admin")
        compose.setContent {
            MaterialTheme { ProfileHermesSettingRow(profileHermesSpec("hide-secrets")!!, ui(settings, state), writers(), emptyList(), true, enabled = true) { } }
        }
        compose.onNodeWithTag("profile-hermes:hide-secrets").assertIsNotEnabled().assertTextContains("Set by your admin", substring = true)
        compose.onNodeWithText("Managed by admin").assertDoesNotExist()
    }

    @Test fun refusingResetUndoSaysItOnlyAtTheCardOrInTheNotice() {
        val fixture = dev.hermes.android.NativeExperienceFixture()
        val active = dev.hermes.android.data.NativeHermesSettings(fixture.client)
        val modelPath = "/api/model/set"
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
        val writes = java.util.concurrent.atomic.AtomicInteger()
        fixture.hermesSettings = JSONObject().put("auxiliary.vision.provider", "openai").put("auxiliary.vision.model", "sample")
        fixture.cue = { path -> if (path != modelPath) null else if (writes.getAndIncrement() == 0) {
            200 to JSONObject().put("ok", true).put("scope", "auxiliary").put("reset", true)
        } else {
            if (writes.get() == 3) { entered.countDown(); check(release.await(10, java.util.concurrent.TimeUnit.SECONDS)) }
            400 to JSONObject().put("detail", "provider required for auxiliary")
        } }
        active.refusalPage = { { line, inline -> if (!inline) notices += line; inline } }
        try {
            kotlinx.coroutines.runBlocking { active.load(force = true) }
            compose.setContent { MaterialTheme {
                val state by active.state.collectAsState()
                dev.hermes.android.ui.NativeProfileHermesMorePage(ProfileHermesUiSession(active, state, emptyList(), true), null)
            } }
            val list = compose.onNodeWithTag("profile-hermes-more")
            val reset = "profile-hermes:reset-auxiliary"
            val undo = "profile-hermes:undo"
            val line = "Couldn't save this setting. Try again."
            list.performScrollToNode(hasTestTag(reset))
            compose.onNodeWithTag(reset).performClick()
            compose.waitUntil(5_000) { writes.get() == 1 && !active.state.value.busy }
            list.performScrollToNode(hasTestTag(undo))
            compose.onNodeWithTag(undo).performClick()
            compose.waitUntil(5_000) { writes.get() == 2 && !active.state.value.busy }
            list.performScrollToNode(hasText(line))
            compose.onAllNodesWithText(line).assertCountEquals(1)
            assertTrue(notices.isEmpty())
            list.performScrollToNode(hasTestTag(undo))
            compose.onNodeWithTag(undo).performClick()
            compose.waitUntil(5_000) { entered.count == 0L }
            list.performScrollToNode(hasTestTag("profile-hermes:advanced"))
            release.countDown()
            compose.waitUntil(5_000) { !active.state.value.busy }
            assertEquals(listOf(line), notices.toList())
            list.performScrollToNode(hasTestTag(reset))
            compose.onAllNodesWithText(line).assertCountEquals(0)
        } finally { release.countDown(); fixture.client.closeNative() }
    }

    @Test fun aRefusalWhoseSheetIsClosedIsSaidInTheNotice() {
        val fixture = dev.hermes.android.NativeExperienceFixture()
        val active = dev.hermes.android.data.NativeHermesSettings(fixture.client)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
        fixture.hermesSettings = JSONObject().put("auxiliary.background_review.enabled", true)
        fixture.cue = { path -> if (path != "/api/config") null else {
            entered.countDown(); check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
            400 to JSONObject().put("detail", "refused for the test")
        } }
        active.refusalPage = { { line, inline -> if (!inline) notices += line; inline } }
        try {
            kotlinx.coroutines.runBlocking { active.load(force = true) }
            compose.setContent { MaterialTheme {
                val state by active.state.collectAsState()
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    dev.hermes.android.ui.NativeProfileHermesModels(ProfileHermesUiSession(active, state, emptyList(), true), null)
                }
            } }
            compose.onNodeWithTag("profile-hermes:learning").performScrollTo().performClick()
            waitForTag("profile-hermes:learning-enabled")
            compose.onNodeWithTag("profile-hermes:learning-enabled").performClick()
            compose.waitUntil(5_000) { entered.count == 0L }
            androidx.test.espresso.Espresso.pressBack()
            compose.onNodeWithTag("profile-learning-sheet").assertDoesNotExist()
            release.countDown()
            compose.waitUntil(5_000) { !active.state.value.busy }
            assertEquals(listOf("Couldn't save this setting. Try again."), notices.toList())
        } finally { release.countDown(); fixture.client.closeNative() }
    }

    @Test fun oneManagedSwitchRefusalIsAnnouncedOnce() {
        val settings = JSONObject().put("security.redact_secrets", true)
        var state by mutableStateOf(NativeHermesSettingsState(profile = "work", settings = settings, loaded = true))
        compose.setContent { MaterialTheme {
            ProfileHermesSettingRow(profileHermesSpec("hide-secrets")!!, ui(settings, state), writers { key, _ ->
                state = state.copy(errorKey = key, errorStatus = 409, errorDetail = "Set by your admin")
            }, emptyList(), true, enabled = true) { }
        } }
        compose.onNodeWithTag("profile-hermes:hide-secrets").performClick().assertIsNotEnabled()
        compose.onAllNodesWithText("Set by your admin").assertCountEquals(1)
        val live = compose.onNodeWithText("Set by your admin", useUnmergedTree = true).fetchSemanticsNode().config
        assertEquals(androidx.compose.ui.semantics.LiveRegionMode.Polite, live[androidx.compose.ui.semantics.SemanticsProperties.LiveRegion])
    }

    @Test fun typedHermesTextSurvivesRefreshAndRefusalWhileUntouchedTextFollows() {
        val key = "memory.provider"
        fun settings(value: String, busy: Boolean = false, refused: Boolean = false) =
            NativeHermesSettingsState(profile = "work", settings = JSONObject().put(key, value), loaded = true,
                busy = busy, errorKey = if (refused) key else "", errorStatus = if (refused) 400 else null)
        var state by mutableStateOf(settings("First"))
        compose.setContent { MaterialTheme {
            dev.hermes.android.ui.ProfileHermesScalarEditor(key, "Provider", state.settings, state, writers { _, value ->
                state = settings(value.toString(), busy = true)
            })
        } }
        val field = compose.onNodeWithTag("profile-hermes-field:$key")
        val save = compose.onNodeWithTag("profile-hermes-save:$key")
        compose.runOnIdle { state = settings("From the computer") }
        field.assertTextContains("From the computer")
        field.performTextReplacement("My words")
        compose.runOnIdle { state = settings("A later refresh") }
        field.assertTextContains("My words")
        save.performClick()
        compose.runOnIdle { state = settings("A later refresh", refused = true) }
        field.assertTextContains("My words")
        save.assertIsEnabled().performClick()
        compose.runOnIdle { state = settings("My words") }
        save.assertDoesNotExist()
        compose.runOnIdle { state = settings("Accepted elsewhere") }
        field.assertTextContains("Accepted elsewhere")
    }

    @Test fun refusalShowsInlineWithTheStoredValueBack() {
        val settings = JSONObject().put("auxiliary.vision.provider", "auto").put("auxiliary.vision.model", "")
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true, errorKey = "auxiliary.vision.provider", errorStatus = 400, errorDetail = "Hermes refused this change.")
        compose.setContent {
            MaterialTheme { ProfileHermesSettingRow(profileHermesSpec("vision-model")!!, ui(settings, state), writers(), emptyList(), true, enabled = true) { } }
        }
        compose.onNodeWithTag("profile-hermes:vision-model").assertTextContains("Same as main model", substring = true)
        compose.onNodeWithText("Hermes refused this change.").assertIsDisplayed()
    }

    @Test fun modelPickerShowsSameAsMainFirstThenAnUnlistedSavedPickAndReasoning() {
        val settings = JSONObject().put("auxiliary.title_generation.provider", "old").put("auxiliary.title_generation.model", "gone").put("model.provider", "main").put("model.default", "main-one")
        val groups = profileModelCatalogFromOptions(listOf("openai" to "gpt-5"))
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true)
        compose.setContent {
            MaterialTheme {
                ProfileHermesModelPickerSheet(settings, state, groups, true, "Chat titles", "title_generation", ProfileHermesModelActions({ _, _, _ -> }, { _, _ -> }))
            }
        }
        val same = compose.onNodeWithTag("profile-helper-model:title_generation:same").assertIsDisplayed()
        val unlisted = compose.onNodeWithTag("profile-helper-model:title_generation:unlisted").assertTextContains("Not set up", substring = true)
        assertTrue(same.fetchSemanticsNode().boundsInRoot.top < unlisted.fetchSemanticsNode().boundsInRoot.top)
        compose.onNodeWithText("Model's default").assertIsDisplayed()
        compose.onNodeWithTag("profile-hermes-model-sheet:title_generation").assertExists()
        compose.onNodeWithText("Chat titles").assertIsDisplayed()
    }

    @Test fun aFailedCatalogueReadDoesNotMarkASavedModelNotSetUp() {
        val settings = JSONObject().put("auxiliary.title_generation.provider", "old").put("auxiliary.title_generation.model", "gone")
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true)
        var catalogLoaded by mutableStateOf<Boolean?>(false)
        compose.setContent {
            MaterialTheme {
                Column {
                    Text(profileModelDisplay(settings, profileHermesModelBinding("title_generation")!!, emptyList(), catalogLoaded))
                    ProfileHermesModelPickerSheet(settings, state, emptyList(), catalogLoaded, "Chat titles", "title_generation", ProfileHermesModelActions({ _, _, _ -> }, { _, _ -> }))
                }
            }
        }
        waitForTag("profile-hermes-model-sheet:title_generation")
        compose.onAllNodesWithText("Not set up", substring = true).assertCountEquals(0)
        compose.onNodeWithText("Couldn't load models").assertIsDisplayed()
        compose.onNodeWithText("No matching models").assertDoesNotExist()
        compose.runOnIdle { catalogLoaded = true }
        waitForTag("profile-helper-model:title_generation:unlisted")
        compose.onNodeWithTag("profile-helper-model:title_generation:unlisted").assertTextContains("Not set up", substring = true)
    }

    @Test fun aModelReadCanBeRetriedAndThePickerMarksALegacyProviderWithoutSavingIt() {
        val settings = JSONObject().put("auxiliary.title_generation.provider", "copilot-legacy").put("auxiliary.title_generation.model", "fixture-model")
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true)
        var loaded by mutableStateOf<Boolean?>(false)
        var groups by mutableStateOf(emptyList<JSONObject>())
        var retries = 0
        val actions = ProfileHermesModelActions({ _, _, _ -> error("Display must not save") }, { _, _ -> }, { if (loaded == false) retries++ })
        compose.setContent {
            MaterialTheme { ProfileHermesModelPickerSheet(settings, state, groups, loaded, "Chat titles", "title_generation", actions) }
        }
        compose.runOnIdle { assertEquals("Opening the sheet must not retry", 0, retries) }
        compose.onNodeWithTag("profile-helper-model:title_generation:retry").performClick()
        compose.runOnIdle { assertEquals(1, retries); loaded = true }
        val list = compose.onNodeWithTag("profile-helper-model:title_generation:list")
        list.performScrollToNode(hasText("No models"))
        compose.onNodeWithText("No models").assertIsDisplayed()
        compose.runOnIdle {
            groups = profileModelCatalogFromOptions(listOf("copilot" to "fixture-model")).onEach {
                it.put("aliases", org.json.JSONArray().put("copilot-legacy"))
            }
        }
        list.performScrollToNode(hasTestTag("profile-helper-model:title_generation:copilot:fixture-model"))
        compose.onNodeWithTag("profile-helper-model:title_generation:copilot:fixture-model").assertIsSelected().performClick()
        assertEquals("copilot-legacy", settings.getString("auxiliary.title_generation.provider"))
    }

    @Test fun learningCarriesRowSixAndSevenTogetherWithoutSaveButtons() {
        val settings = JSONObject().put("auxiliary.background_review.enabled", false)
            .put("auxiliary.background_review.provider", "auto").put("auxiliary.background_review.model", "")
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true)
        compose.setContent { MaterialTheme { ProfileHermesLearningSheet(settings, state, emptyList(), true, writers()) } }
        compose.onNodeWithText("Learn after each reply").assertIsDisplayed()
        compose.onNodeWithTag("profile-learning-model:same").assertIsDisplayed()
        compose.onNodeWithText("Save").assertDoesNotExist()
    }

    @Test fun helperEffortReachesEveryHelperTask() {
        val settings = JSONObject()
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true)
        compose.setContent { MaterialTheme { ProfileHermesHelperEffortSheet(settings, state, ProfileHermesModelActions({ _, _, _ -> }, { _, _ -> })) } }
        profileHelperTasks().forEach { binding ->
            compose.onNodeWithTag("profile-helper-effort-list").performScrollToNode(hasTestTag("profile-helper-effort:${binding.task}"))
            compose.onNodeWithTag("profile-helper-effort:${binding.task}").assertIsDisplayed()
        }
    }

    @Test fun settingsSearchOpensAProfileSettingDirectly() {
        var opened = ""
        compose.setContent {
            MaterialTheme { SettingsOverview(emptyMap(), { opened = it }, entries = profileSettingSearchEntries()) }
        }
        compose.onNodeWithTag("settings-search").performTextInput("fast title model")
        compose.onNodeWithText("Choose a fast title model").performClick()
        assertEquals(profileSettingRoute("title-fast-model"), opened)
    }

    @Test fun settingsSearchShowsOneResultForAProfileSettingAndItsChatCommand() {
        compose.setContent {
            MaterialTheme { SettingsOverview(emptyMap(), {}, entries = profileSettingSearchEntries()) }
        }
        compose.onNodeWithTag("settings-search").performTextInput("personality")
        compose.onAllNodesWithText("Personality").assertCountEquals(1)
        compose.onNodeWithTag("settings-search").performTextReplacement("chat command")
        compose.onNodeWithText("Personality").assertIsDisplayed()
    }

    /** 457: a chosen zone could be swapped for another but never cleared again. */
    @Test fun aChosenTimeZoneGoesBackToTheComputersClock() {
        val settings = filledSettings().put("timezone", "Asia/Tokyo")
        val sets = mutableListOf<Pair<String, Any?>>()
        compose.setContent {
            MaterialTheme {
                ProfileHermesSettingSheet(profileHermesSpec("time-zone")!!, settings,
                    NativeHermesSettingsState(profile = "work", settings = settings, loaded = true), emptyList(), true, writers { key, value -> sets += key to value })
            }
        }
        compose.onNodeWithText("Use the computer's clock").performClick()
        assertEquals(listOf<Pair<String, Any?>>("timezone" to ""), sets)
    }

    /** 457: a running Hermes keeps the old zone until it starts again, and nothing said so. */
    @Test fun aChangedTimeZoneSaysHermesHasToRestart() {
        var settings by mutableStateOf(filledSettings().put("timezone", "Asia/Tokyo"))
        compose.setContent {
            MaterialTheme {
                ProfileHermesSettingSheet(profileHermesSpec("time-zone")!!, settings,
                    NativeHermesSettingsState(profile = "work", settings = settings, loaded = true), emptyList(), true,
                    writers { key, value -> settings = JSONObject(settings.toString()).put(key, value) })
            }
        }
        val line = "Restart Hermes to finish"
        compose.onAllNodesWithText(line).assertCountEquals(0)
        compose.onNodeWithText("Use the computer's clock").performClick()
        compose.onNodeWithText(line).assertIsDisplayed()
        // Back on the zone Hermes is running on, there is nothing left to finish.
        compose.onNodeWithTag("profile-time-zone-search").performTextInput("Tokyo")
        waitForTag("profile-time-zone:Asia/Tokyo")
        compose.onNodeWithTag("profile-time-zone:Asia/Tokyo").performClick()
        compose.onAllNodesWithText(line).assertCountEquals(0)
    }

    private fun filledSettings(): JSONObject = JSONObject()
        .put("auxiliary.title_generation.enabled", true)
        .put("auxiliary.title_generation.provider", "auto").put("auxiliary.title_generation.model", "")
        .put("auxiliary.compression.provider", "auto").put("auxiliary.compression.model", "")
        .put("auxiliary.vision.provider", "auto").put("auxiliary.vision.model", "")
        .put("delegation.provider", "").put("delegation.model", "")
        .put("auxiliary.background_review.enabled", true)
        .put("auxiliary.background_review.provider", "auto").put("auxiliary.background_review.model", "")
        .put("display.personality", "")
        .put("display.prompt_suggestions", true)
        .put("agent.reasoning_effort", "")
        .put("timezone", "")
        .put("memory.memory_enabled", true).put("memory.user_profile_enabled", true)

    @Test fun profilePageRendersExactlyTheElevenVitalRowsAndValues() {
        val settings = filledSettings()
        val session = ui(settings)
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProfileHermesModelsContent(session, writers(), null)
                    ProfileHermesMemoryContent(session, writers())
                    ProfileHermesBehaviorContent(session, writers(), null)
                }
            }
        }
        val rows = listOf(
            "title-model", "title-enabled", "condense-model", "vision-model", "learning", "helpers-model",
            "reasoning-effort", "personality", "time-zone", "remember-notes", "remember-about-you",
        )
        rows.forEach { compose.onNodeWithTag("profile-hermes:$it").performScrollTo().assertIsDisplayed() }
        listOf(
            "reasoning-effort" to "Model's default",
            "personality" to "None",
            "time-zone" to "Computer's clock",
            "learning" to "Same as main model",
            "remember-notes" to "On",
            "remember-about-you" to "On",
        ).forEach { (id, value) ->
            compose.onNodeWithTag("profile-hermes:$id").performScrollTo().assertTextContains(value, substring = true)
        }
        listOf("learning-model", "helper-effort", "title-fast-model", "fallback-providers", "approval-model").forEach {
            compose.onNodeWithTag("profile-hermes:$it").assertDoesNotExist()
        }
    }

    @Test fun morePageShowsEveryUsefulRowAndCollapsedAdvancedHoldsTheFortyRareRows() {
        val settings = filledSettings()
        compose.setContent { MaterialTheme { ProfileHermesMoreContent(ui(settings), writers(), null) } }
        val list = compose.onNodeWithTag("profile-hermes-more")
        ProfileHermesMoreGroups.keys.forEach { title ->
            list.performScrollToNode(hasTestTag("profile-hermes-more:$title"))
            compose.onNodeWithTag("profile-hermes-more:$title").assertIsDisplayed()
        }
        ProfileHermesUsefulSpecs.forEach { spec ->
            list.performScrollToNode(hasTestTag("profile-hermes:${spec.id}"))
            compose.onNodeWithTag("profile-hermes:${spec.id}").assertIsDisplayed()
        }
        list.performScrollToNode(hasTestTag("profile-hermes:advanced"))
        compose.onNodeWithTag("profile-hermes:advanced").assertIsDisplayed()
        compose.onNodeWithTag("profile-hermes:title-fast-model").assertDoesNotExist()
        compose.onNodeWithTag("profile-hermes:learning-model").assertDoesNotExist()
        compose.onNodeWithTag("profile-hermes:helper-effort").assertDoesNotExist()
        compose.onNodeWithTag("profile-hermes:advanced").performClick()
        compose.waitForIdle()
        ProfileHermesRareSpecs.forEach { spec -> compose.onNodeWithTag("profile-hermes:${spec.id}").assertExists() }
        ProfileHermesRareSpecs.forEach { spec -> compose.onAllNodesWithTag("profile-hermes:${spec.id}").assertCountEquals(1) }
        compose.onNodeWithTag("profile-hermes:learning-model").assertDoesNotExist()
        compose.onNodeWithTag("profile-hermes:helper-effort").assertDoesNotExist()
    }

    @Test fun moreResetShowsInlineUndoWithoutADialog() {
        var resets = 0
        val settings = filledSettings()
        val writers = ProfileHermesWriters(set = { _, _ -> }, model = ProfileHermesModelActions({ _, _, _ -> }, { _, _ -> }), reset = { done -> resets++; done(true) }, reload = {})
        compose.setContent { MaterialTheme { ProfileHermesMoreContent(ui(settings), writers, null) } }
        val list = compose.onNodeWithTag("profile-hermes-more")
        list.performScrollToNode(hasTestTag("profile-hermes:reset-auxiliary"))
        compose.onNodeWithTag("profile-hermes:reset-auxiliary").performClick()
        assertEquals(1, resets)
        list.performScrollToNode(hasTestTag("profile-hermes:undo"))
        compose.onNodeWithTag("profile-hermes:undo").assertIsDisplayed()
        compose.onNodeWithText("Use main model for all", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Save").assertDoesNotExist()
        compose.onNodeWithText("Cancel").assertDoesNotExist()
    }

    @Test fun aResetRefusedOffScreenDoesNotOfferUndo() {
        val fixture = dev.hermes.android.NativeExperienceFixture()
        val active = dev.hermes.android.data.NativeHermesSettings(fixture.client)
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val notices = java.util.concurrent.CopyOnWriteArrayList<String>()
        fixture.hermesSettings = JSONObject().put("auxiliary.vision.provider", "openai").put("auxiliary.vision.model", "sample")
        fixture.cue = { path -> if (path != "/api/model/set") null else {
            entered.countDown(); check(release.await(10, java.util.concurrent.TimeUnit.SECONDS))
            400 to JSONObject().put("detail", "provider required for auxiliary")
        } }
        active.refusalPage = { { line, inline -> if (!inline) notices += line; inline } }
        try {
            kotlinx.coroutines.runBlocking { active.load(force = true) }
            compose.setContent { MaterialTheme {
                val state by active.state.collectAsState()
                dev.hermes.android.ui.NativeProfileHermesMorePage(ProfileHermesUiSession(active, state, emptyList(), true).apply { accountKey = "work" }, null)
            } }
            val list = compose.onNodeWithTag("profile-hermes-more")
            val reset = "profile-hermes:reset-auxiliary"
            val undo = "profile-hermes:undo"
            list.performScrollToNode(hasTestTag(reset))
            compose.onNodeWithTag(reset).performClick()
            compose.waitUntil(5_000) { entered.count == 0L }
            list.performScrollToNode(hasTestTag("profile-hermes:advanced"))
            release.countDown()
            compose.waitUntil(5_000) { !active.state.value.busy }
            compose.waitForIdle()
            list.performScrollToNode(hasTestTag(reset))
            compose.onAllNodesWithTag(undo).assertCountEquals(0)
            assertEquals(listOf("Couldn't save this setting. Try again."), notices.toList())
        } finally { release.countDown(); fixture.client.closeNative() }
    }

    @Test fun resetUndoKeepsItsSnapshotAndRestoredPrefixThroughARebuild() {
        val fixture = dev.hermes.android.NativeExperienceFixture()
        val active = dev.hermes.android.data.NativeHermesSettings(fixture.client)
        val writes = java.util.concurrent.atomic.AtomicInteger()
        fixture.hermesSettings = JSONObject().put("auxiliary.vision.provider", "openai").put("auxiliary.vision.model", "vision-a")
            .put("auxiliary.compression.provider", "openai").put("auxiliary.compression.model", "compress-a")
            .put("auxiliary.approval.provider", "openai").put("auxiliary.approval.model", "approval-a")
        fixture.cue = { path -> if (path != "/api/model/set") null else when (writes.getAndIncrement()) {
            0, 1, 2 -> 200 to JSONObject().put("ok", true)
            3 -> 400 to JSONObject().put("detail", "provider required for auxiliary")
            else -> 200 to JSONObject().put("ok", true)
        } }
        active.refusalPage = { { line, inline -> inline } }
        try {
            kotlinx.coroutines.runBlocking { active.load(force = true) }
            val window = StateRestorationTester(compose)
            window.setContent { MaterialTheme {
                val state by active.state.collectAsState()
                dev.hermes.android.ui.NativeProfileHermesMorePage(ProfileHermesUiSession(active, state, emptyList(), true).apply { accountKey = "work" }, null)
            } }
            val list = compose.onNodeWithTag("profile-hermes-more")
            val reset = "profile-hermes:reset-auxiliary"
            val undo = "profile-hermes:undo"
            list.performScrollToNode(hasTestTag(reset))
            compose.onNodeWithTag(reset).performClick()
            compose.waitUntil(5_000) { writes.get() == 1 && !active.state.value.busy }
            list.performScrollToNode(hasTestTag(undo))
            compose.onNodeWithTag(undo).performClick()
            compose.waitUntil(5_000) { writes.get() == 4 && !active.state.value.busy }
            window.emulateSavedInstanceStateRestore()
            compose.waitForIdle()
            list.performScrollToNode(hasTestTag(undo))
            compose.onNodeWithTag(undo).performClick()
            compose.waitUntil(5_000) { writes.get() == 5 && !active.state.value.busy }
            compose.waitUntil(5_000) { compose.onAllNodesWithTag(undo).fetchSemanticsNodes().isEmpty() }
            val tasks = fixture.requests.filter { it.optString("method") == "POST" && it.optString("path") == "/api/model/set" }
                .map { it.optJSONObject("body")?.optString("task").orEmpty() }
            assertEquals("the second Undo asks only for the one Hermes refused", listOf("__reset__", "vision", "compression", "approval", "approval"), tasks)
            compose.onNodeWithText("Undone").assertIsDisplayed()
        } finally { fixture.client.closeNative() }
    }

    @Test fun typedSettingTextSurvivesClosingAndReopeningItsSheetAndARebuild() {
        val settings = JSONObject().put("auxiliary.title_generation.language", "English")
        var accountKey by mutableStateOf("account-a")
        var profile by mutableStateOf("work")
        val fieldTag = "profile-hermes-field:auxiliary.title_generation.language"
        val window = StateRestorationTester(compose)
        window.setContent { MaterialTheme {
            ProfileHermesMoreContent(
                ProfileHermesUiSession(null, NativeHermesSettingsState(profile = profile, settings = settings, loaded = true),
                    emptyList(), true).apply { this.accountKey = accountKey },
                writers(), null)
        } }
        fun openTitleLanguage() {
            val list = compose.onNodeWithTag("profile-hermes-more")
            list.performScrollToNode(hasTestTag("profile-hermes:title-language"))
            compose.onNodeWithTag("profile-hermes:title-language").performClick()
            waitForTag(fieldTag)
        }
        fun closeSheet() {
            fun gone() = compose.onAllNodesWithTag(fieldTag).fetchSemanticsNodes().isEmpty()
            androidx.test.espresso.Espresso.pressBack()
            // With the keyboard open the first Back only closes that.
            if (runCatching { compose.waitUntil(2_000) { gone() } }.isFailure) androidx.test.espresso.Espresso.pressBack()
            compose.waitUntil(5_000) { gone() }
        }
        openTitleLanguage()
        compose.onNodeWithTag(fieldTag).performTextReplacement("Draft words")
        closeSheet()
        openTitleLanguage()
        compose.onNodeWithTag(fieldTag).assertTextContains("Draft words")
        closeSheet()
        window.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        openTitleLanguage()
        compose.onNodeWithTag(fieldTag).assertTextContains("Draft words")
        closeSheet()
        compose.runOnIdle { accountKey = "account-b" }
        compose.waitForIdle()
        openTitleLanguage()
        compose.onNodeWithTag(fieldTag).assertTextContains("English")
        closeSheet()
        compose.runOnIdle { profile = "personal" }
        compose.waitForIdle()
        openTitleLanguage()
        compose.onNodeWithTag(fieldTag).assertTextContains("English")
        closeSheet()
        compose.runOnIdle { accountKey = "account-a"; profile = "work" }
        compose.waitForIdle()
        openTitleLanguage()
        compose.onNodeWithTag(fieldTag).assertTextContains("Draft words")
    }

    @Test fun directFocusOpensTheOwningSheetAndRevealsARareInlineRow() {
        val settings = filledSettings()
        compose.setContent { MaterialTheme { ProfileHermesMoreContent(ui(settings), writers(), "fallback-providers") } }
        waitForTag("profile-hermes-sheet:fallbacks")
        compose.onNodeWithTag("profile-hermes-sheet:fallbacks").assertIsDisplayed()
    }

    /** Folding the phone, or unlocking it, opened the sheet again that he had closed. Tapping its search result again does open it. */
    @Test fun aSheetHeClosedStaysClosedWhenThePageIsBuiltAgain() {
        val session = ui(filledSettings())
        val restoration = StateRestorationTester(compose)
        var looked by mutableStateOf<String?>(null)
        restoration.setContent { MaterialTheme { dev.hermes.android.ui.SettingsLookupHost(looked, { looked = null }) {
            ProfileHermesMoreContent(session, writers(), "fallback-providers")
        } } }
        waitForTag("profile-hermes-sheet:fallbacks")
        fun open() = compose.onAllNodesWithTag("profile-hermes-sheet:fallbacks").fetchSemanticsNodes().isNotEmpty()
        androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
        compose.waitUntil(10_000) { !open() }
        restoration.emulateSavedInstanceStateRestore()
        compose.waitForIdle()
        assertTrue("the sheet he closed is open again", !open())
        compose.runOnIdle { looked = "Backup models" }
        compose.waitUntil(10_000) { open() }
    }

    @Test fun directFocusRevealsARareInlineRowInsideExpandedAdvanced() {
        val settings = filledSettings()
        compose.setContent { MaterialTheme { ProfileHermesMoreContent(ui(settings), writers(), "show-subagents") } }
        waitForTag("profile-hermes:show-subagents")
        compose.waitUntil(10_000) {
            runCatching { compose.onNodeWithTag("profile-hermes:show-subagents").assertIsDisplayed(); true }.getOrDefault(false)
        }
    }

    @Test fun modelsFocusOpensLearningAndHelperEffortSheets() {
        val settings = filledSettings()
        var focus by mutableStateOf("learning-enabled")
        compose.setContent { MaterialTheme { ProfileHermesModelsContent(ui(settings), writers(), focus) } }
        waitForTag("profile-learning-sheet")
        compose.onNodeWithTag("profile-learning-sheet").assertIsDisplayed()
        compose.runOnIdle { focus = "helper-effort" }
        waitForTag("profile-helper-effort-sheet")
        compose.onNodeWithTag("profile-helper-effort-sheet").assertIsDisplayed()
    }

    /** The page opened from the search without its sheet, which then came by itself at the next tap. */
    @Test fun aSearchResultWithoutARowOpensItsSheetAtOnce() {
        val settings = filledSettings()
        var focus by mutableStateOf("helper-effort")
        compose.setContent { MaterialTheme { dev.hermes.android.ui.SettingsLookupHost("Reasoning by task", {}) {
            ProfileHermesModelsContent(ui(settings), writers(), focus)
        } } }
        waitForTag("profile-helper-effort-sheet")
        compose.runOnIdle { focus = "learning-model" }
        waitForTag("profile-learning-sheet")
    }

    @Test fun everyHelperPickerCarriesRowFourteenAndCronOrBackgroundReviewDoesNot() {
        val settings = filledSettings()
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true)
        val tasks = profileHelperTasks()
        var current by mutableStateOf(tasks.first().task)
        compose.setContent {
            MaterialTheme {
                ProfileHermesModelPickerSheet(settings, state, emptyList(), true, profileHelperTaskLabel(current), current, ProfileHermesModelActions({ _, _, _ -> }, { _, _ -> }))
            }
        }
        tasks.forEach { binding ->
            compose.runOnIdle { current = binding.task }
            compose.waitForIdle()
            compose.onNodeWithTag("profile-hermes-model-sheet:${binding.task}").assertExists()
            compose.onNodeWithTag("profile-helper-effort:${binding.task}").assertExists()
        }
        listOf("cron", "background_review").forEach { task ->
            compose.runOnIdle { current = task }
            compose.waitForIdle()
            compose.onNodeWithTag("profile-hermes-model-sheet:$task").assertExists()
            compose.onNodeWithTag("profile-helper-effort:$task").assertDoesNotExist()
        }
        listOf("moa_reference", "moa_aggregator").forEach { task ->
            assertTrue(task !in tasks.map { it.task })
            assertTrue(task !in profileHelperTasks().map { it.task })
        }
        assertTrue(profileHelperTasks().all(::profileHermesSupportsEffort))
    }

    @Test fun moaSheetShowsItsModelRowsAndVoiceNotesShowsEveryTranscriptionField() {
        val settings = filledSettings()
            .put("moa.presets", JSONObject().put("default", JSONObject()))
            .put("moa.default_preset", "default").put("moa.save_traces", false).put("moa.privacy_filter", "")
            .put("auxiliary.moa_reference", JSONObject().put("provider", "auto").put("model", ""))
            .put("auxiliary.moa_aggregator", JSONObject().put("provider", "auto").put("model", ""))
            .put("stt.enabled", true).put("stt.provider", "auto").put("stt.local.model", "base").put("stt.language", "en")
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true)
        compose.setContent {
            MaterialTheme { ProfileHermesSettingSheet(profileHermesSpec("moa-settings")!!, settings, state, emptyList(), true, writers()) }
        }
        compose.onNodeWithTag("profile-hermes-moa-model:moa_reference").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("profile-hermes-moa-model:moa_aggregator").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("profile-hermes-moa-model:moa_reference").performClick()
        waitForTag("profile-hermes-model-sheet:moa_reference")
        compose.onNodeWithTag("profile-hermes-model-sheet:moa_reference").assertIsDisplayed()
        compose.onNodeWithTag("profile-helper-effort:moa_reference").assertDoesNotExist()
        compose.onNodeWithText("Back").performClick()
        compose.onNodeWithTag("profile-hermes-moa-model:moa_aggregator").performScrollTo().assertIsDisplayed()
    }

    @Test fun voiceNotesSheetShowsEveryTranscriptionField() {
        val settings = filledSettings()
            .put("stt.enabled", true).put("stt.provider", "auto").put("stt.local.model", "base").put("stt.language", "en")
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true)
        compose.setContent {
            MaterialTheme { ProfileHermesSettingSheet(profileHermesSpec("voice-notes")!!, settings, state, emptyList(), true, writers()) }
        }
        compose.onNodeWithTag("profile-hermes-field:stt.provider").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("profile-hermes-field:stt.local.model").performScrollTo().assertIsDisplayed()
        compose.onNodeWithTag("profile-hermes-field:stt.language").performScrollTo().assertIsDisplayed()
    }

    @Test fun managedConfigDimsAChoiceRowWhileModelRefusalStaysEditableInline() {
        val settings = filledSettings().put("display.personality", "pirate")
        val managed = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true,
            errorKey = "display.personality", errorStatus = 409, errorDetail = "Managed by admin")
        val refused = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true,
            errorKey = "auxiliary.title_generation.provider", errorStatus = 409, errorDetail = "Hermes refused this change.")
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProfileHermesSettingRow(profileHermesSpec("personality")!!, ui(settings, managed), writers(), emptyList(), true, enabled = true) { }
                    ProfileHermesSettingRow(profileHermesSpec("title-model")!!, ui(settings, refused), writers(), emptyList(), true, enabled = true) { }
                }
            }
        }
        compose.onNodeWithTag("profile-hermes:personality").performScrollTo().assertIsNotEnabled()
        compose.onNodeWithTag("profile-hermes:title-model").performScrollTo().assertIsEnabled()
        compose.onAllNodesWithText("Set by your admin", substring = true).assertCountEquals(1)
        compose.onNodeWithText("Hermes refused this change.").performScrollTo().assertIsDisplayed()
    }

    @Test fun copyCorrectionsRenderHonestCopyAndKeepLegacyDelayReads() {
        val settings = filledSettings()
            .put("display.show_cost", true).put("voice.auto_tts", false).put("human_delay.mode", "typing")
        val state = NativeHermesSettingsState(profile = "work", settings = settings, loaded = true)
        compose.setContent {
            MaterialTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ProfileHermesSettingRow(profileHermesSpec("show-cost")!!, ui(settings, state), writers(), emptyList(), true, enabled = true) { }
                    ProfileHermesSettingRow(profileHermesSpec("auto-speech")!!, ui(settings, state), writers(), emptyList(), true, enabled = true) { }
                    ProfileHermesSettingRow(profileHermesSpec("human-delay-mode")!!, ui(settings, state), writers(), emptyList(), true, enabled = true) { }
                }
            }
        }
        compose.onNodeWithTag("profile-hermes:show-cost").performScrollTo().assertTextContains("On your computer", substring = true)
        compose.onNodeWithTag("profile-hermes:auto-speech").performScrollTo().assertTextContains("After a reconnect", substring = true)
        compose.onNodeWithTag("profile-hermes:human-delay-mode").performScrollTo().assertTextContains("Typing", substring = true).performClick()
        compose.onNodeWithText("Natural").assertIsDisplayed()
        compose.onNodeWithText("Custom").assertIsDisplayed()
        compose.onNodeWithText("Fixed").assertDoesNotExist()
    }
}
