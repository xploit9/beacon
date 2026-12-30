@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeHermesSettingsState
import org.json.JSONObject

internal class ProfileHermesModelActions(
    val pick: (ProfileHermesModelBinding, String, String) -> Unit,
    val effort: (ProfileHermesModelBinding, String) -> Unit,
    val refresh: ((Boolean) -> Unit)? = null,
)

internal fun profileHermesReasoningStops(groups: List<JSONObject>, model: Pair<String, String>,
    main: Pair<String, String> = model): List<String> {
    val (provider, id) = if (model.second.isBlank() && (model.first.isBlank() || model.first == "auto")) main else model
    val slug = pickerGroupNamed(groups, provider)
    val facts = reasoningFacts(null, modelReasoningInventory(groups.firstOrNull { it.string("provider_id") == slug }, id))
    return reasoningLevelStops(facts.options, facts.declared, facts.canDisable)
}

internal fun profileHelperTaskLabel(task: String): String = when (task) {
    "delegation" -> "Helpers"
    "title_generation" -> "Chat titles"
    "vision" -> "Images"
    "compression" -> "Condensing"
    "approval" -> "Auto-approvals"
    "mcp" -> "MCP helper"
    "review" -> "Review helper"
    "voice_chat" -> "Voice chat helper"
    "triage_specifier" -> "Board sorting"
    "kanban_decomposer" -> "Board tasks"
    "profile_describer" -> "Description writer"
    "curator" -> "Tidy-up"
    "goal_judge" -> "Goal check"
    "memory_query_rewrite" -> "Memory search helper"
    "tts_audio_tags" -> "Speech tags helper"
    "group_router" -> "Group chat router"
    "monitor" -> "Message monitor"
    "cron" -> "Schedules"
    "background_review" -> "Learning"
    "moa_reference" -> "Reference model"
    "moa_aggregator" -> "Aggregator"
    else -> task
}

internal fun profileModelErrorKey(binding: ProfileHermesModelBinding): String = binding.blockKey ?: binding.providerKey
internal fun profileModelEffortErrorKey(binding: ProfileHermesModelBinding): String? = binding.effortKey ?: binding.blockKey
internal fun profileHermesManaged(state: NativeHermesSettingsState): Boolean = profileHermesIsManagedConfig(state.errorStatus, state.errorKey)

@Composable internal fun profileModelDisplay(
    settings: JSONObject, binding: ProfileHermesModelBinding, groups: List<JSONObject>, catalogLoaded: Boolean?,
): String {
    val pair = profileModelPair(settings, binding)
    if (profileModelIsSameAsMain(pair, binding)) return uiText("Same as main model")
    if (pair.second.isBlank()) return uiText("No model")
    val provider = remember(groups, pair) { currentPickerProvider(groups, pair.first, pair.second) }
    val group = groups.firstOrNull { it.string("provider_id") == provider }
    val providerLabel = group?.let { shortProviderLabel(it.string("provider", it.string("label", provider))) } ?: pair.first
    val model = group?.let { (it.rows("models") + it.rows("extra_models")).firstOrNull { model -> model.string("id") == pair.second } }
    val name = listOf(modelTitle(model?.string("label").orEmpty(), pair.second), providerLabel).filter(String::isNotBlank).joinDots()
    return if (catalogLoaded == true && model == null) joinDots(name, uiText("Not set up")) else name
}

@Composable internal fun profileReasoningDisplay(effort: String): String =
    if (effort.isBlank()) uiText("Model's default") else uiText(reasoningLevelLabel(effort))

@Composable internal fun ProfileHermesModelPickerSheet(
    settings: JSONObject, state: NativeHermesSettingsState, groups: List<JSONObject>, catalogLoaded: Boolean?,
    title: String, task: String, actions: ProfileHermesModelActions,
) {
    val binding = profileHermesModelBinding(task) ?: return
    val managed = profileHermesManaged(state)
    var query by rememberSaveable(task, state.profile) { mutableStateOf("") }
    val pair = profileModelPair(settings, binding)
    val main = settings.string("model.provider") to settings.string("model.default")
    val same = profileSameAsMainModel(binding)
    val mainLabel = listOf(main.second, main.first).filter(String::isNotBlank).joinDots().ifBlank { uiText("No model") }
    Column(Modifier.fillMaxWidth().fillMaxHeight(0.88f).testTag("profile-hermes-model-sheet:$task")) {
        Text(uiText(title), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        if (actions.refresh != null) SettingsActionRow(uiText("Refresh models"), { actions.refresh.invoke(true) })
        if (managed) SheetSection { SettingsValueRow(uiText("Set by your admin")) }
        if (!managed && state.errorKey == profileModelErrorKey(binding)) SheetSection {
            SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
        }
        ModelPickerBody(
            catalogGroups = groups, selectedProvider = pair.first, selectedModel = pair.second,
            query = query, onQuery = { query = it }, enabled = !state.busy && !managed,
            sameAsMain = true, sameProvider = same.first, sameModel = same.second, mainModel = mainLabel,
            loaded = catalogLoaded, tagPrefix = "profile-helper-model:$task", onRetry = actions.refresh?.let { retry -> { retry(false) } },
            onPick = { provider, model -> actions.pick(binding, provider, model) },
        )
        if (profileHermesSupportsEffort(binding)) {
            SheetSection(title = uiText("Reasoning by task"), testTag = "profile-helper-effort:$task") {
                if (managed) SettingsValueRow(uiText("Set by your admin"))
                else {
                    val errorKey = profileModelEffortErrorKey(binding)
                    if (state.errorKey.isNotBlank() && state.errorKey == errorKey && errorKey != profileModelErrorKey(binding)) {
                        SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
                        SettingsDivider()
                    }
                    Box(Modifier.padding(16.dp)) {
                        val saved = profileModelEffort(settings, binding)
                        ReasoningChoice(
                            remember(groups, pair, main) { profileHermesReasoningStops(groups, pair, main) }, saved, enabled = !state.busy,
                            defaultLabel = uiText("Model's default"),
                            showMeter = false,
                            onPick = { value -> actions.effort(binding, value) },
                        )
                    }
                }
            }
        }
    }
}
@Composable internal fun ProfileHermesHelperEffortSheet(
    settings: JSONObject, state: NativeHermesSettingsState, actions: ProfileHermesModelActions, groups: List<JSONObject> = emptyList(),
) {
    val managed = profileHermesManaged(state)
    val main = settings.string("model.provider") to settings.string("model.default")
    Column(Modifier.fillMaxWidth().fillMaxHeight(0.88f).testTag("profile-helper-effort-sheet")) {
        Text(uiText("Reasoning by task"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        if (managed) SheetSection { SettingsValueRow(uiText("Set by your admin")) }
        SettingsList(Modifier.weight(1f).fillMaxWidth(), testTag = "profile-helper-effort-list") {
            profileHelperTasks().forEach { binding ->
                item(key = "effort:${binding.task}") {
                    SettingsSection(title = uiText(profileHelperTaskLabel(binding.task)), testTag = "profile-helper-effort:${binding.task}") {
                        val errorKey = profileModelEffortErrorKey(binding)
                        if (state.errorKey.isNotBlank() && state.errorKey == errorKey) {
                            SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
                            SettingsDivider()
                        }
                        Box(Modifier.padding(16.dp)) {
                            val saved = profileModelEffort(settings, binding)
                            val model = profileModelPair(settings, binding)
                            ReasoningChoice(
                                remember(groups, model, main) { profileHermesReasoningStops(groups, model, main) }, saved, enabled = !state.busy && !managed,
                                defaultLabel = uiText("Model's default"),
                                showMeter = false,
                                onPick = { value -> actions.effort(binding, value) },
                            )
                        }
                    }
                }
            }
        }
    }
}
