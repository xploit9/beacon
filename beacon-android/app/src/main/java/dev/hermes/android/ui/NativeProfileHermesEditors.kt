@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.hermes.android.data.NativeHermesSettingsState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

internal class ProfileHermesWriters(
    val set: (String, Any?) -> Unit,
    val model: ProfileHermesModelActions,
    val reset: ((Boolean) -> Unit) -> Unit,
    val reload: () -> Unit,
    val setTtsProvider: (String) -> Unit = { provider -> set("tts.provider", provider) },
    val onSurface: ((() -> Boolean) -> ProfileHermesWriters)? = null,
) {
    fun at(visible: () -> Boolean) = onSurface?.invoke(visible) ?: this
}

internal fun profileNumberText(key: String, value: Any?): String {
    if (value !is Number) return value?.takeUnless { it == JSONObject.NULL }?.toString().orEmpty()
    return when (key) {
        "compression.threshold", "compression.target_ratio" -> "${(value.toDouble() * 100).roundToInt()}%"
        else -> value.toString()
    }
}

private fun profileNumberValue(key: String, text: String): Number {
    val clean = text.trim()
    if (key == "compression.threshold" || key == "compression.target_ratio") return clean.removeSuffix("%").trim().toDouble() / 100.0
    return if ('.' in clean) clean.toDouble() else clean.toLong()
}

private fun profileNumberSendable(key: String, text: String): Number? = runCatching {
    profileNumberValue(key, text).also { value ->
        val number = value.toDouble()
        check(number.isFinite())
        if (key == "compression.threshold" || key == "compression.target_ratio") check(number in 0.0..1.0)
    }
}.getOrNull()

private fun profileFieldText(value: Any?): String = when (value) {
    null, JSONObject.NULL -> ""
    is String -> value
    is Number, is Boolean -> value.toString()
    else -> value.toString()
}

@Composable private fun rememberHermesFieldEdit(
    state: NativeHermesSettingsState, key: String, current: String, matches: (String) -> Boolean = { it == current },
): MutableState<String?> {
    val profile = state.profile
    val saver = listSaver<String?, String>(
        save = { value -> value?.let { listOf(profile, it) }.orEmpty() },
        restore = { saved -> saved.takeIf { it.size == 2 && it[0] == profile }?.get(1) },
    )
    val edit = rememberSaveable(profile, key, stateSaver = saver) { mutableStateOf<String?>(null) }
    LaunchedEffect(current, state.busy, state.errorKey) {
        if (!state.busy && state.errorKey != key && edit.value?.let(matches) == true) edit.value = null
    }
    return edit
}

private fun hermesFieldLines(text: String): List<String> = text.lines().map(String::trim).filter(String::isNotBlank)

@Composable internal fun ProfileHermesScalarEditor(
    key: String, label: String, settings: JSONObject, state: NativeHermesSettingsState,
    writers: ProfileHermesWriters, choices: List<String> = emptyList(), number: Boolean = false,
    multiline: Boolean = false,
) {
    val raw = settings.opt(key).takeUnless { it == JSONObject.NULL }
    val managed = profileHermesManaged(state)
    val enabled = !managed && !state.busy
    val offered = choices.ifEmpty { ProfileHermesFieldChoices[key].orEmpty() }
    when {
        raw is Boolean -> SettingsSwitchRow(uiText(label), raw, { writers.set(key, it) }, enabled = enabled,
            summary = if (managed && state.errorKey != key) uiText("Set by your admin") else "")
        offered.isNotEmpty() -> {
            val current = if (key == "tools.tool_search.enabled") raw?.toString().orEmpty() else profileFieldText(raw)
            SettingsChoiceRow(uiText(label), current, offered, { selected -> writers.set(key, profileChoiceWireValue(key, selected)) },
                optionLabels = offered.associateWith { value -> ProfileHermesFieldChoiceLabels[value] ?: value.replaceFirstChar(Char::uppercase) },
                enabled = enabled, style = ChoiceStyle.Menu, hint = if (managed) uiText("Set by your admin") else "")
        }
        else -> {
            val current = if (number) profileNumberText(key, raw) else profileFieldText(raw)
            fun same(text: String) = text == current || number && raw is Number && profileNumberSendable(key, text)?.toDouble() == raw.toDouble()
            var edit by rememberHermesFieldEdit(state, key, current, ::same)
            val text = edit ?: current
            val value = if (number) profileNumberSendable(key, text) else text
            SettingsTextFieldRow(
                uiText(label), text, { edit = it.takeUnless { it == current } }, saveLabel = uiText("Save"),
                onSave = { value?.let { writers.set(key, it) } },
                dirty = value != null && !same(text), enabled = enabled, singleLine = !multiline,
                fieldTestTag = "profile-hermes-field:$key", saveTestTag = "profile-hermes-save:$key",
            )
            if (managed) SettingsValueRow(uiText("Set by your admin"))
        }
    }
}

@Composable private fun ProfileHermesSimpleSheet(
    spec: ProfileHermesSettingSpec, settings: JSONObject, state: NativeHermesSettingsState,
    writers: ProfileHermesWriters,
) {
    val rows = when (spec.editor) {
        ProfileHermesEditor.CompositeNumbers, ProfileHermesEditor.CompositeText, ProfileHermesEditor.CompositeBoolNumber,
        ProfileHermesEditor.VoiceNotes -> spec.keys
        else -> spec.keys.take(1)
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("profile-hermes-sheet:${spec.id}")) {
        Text(uiText(spec.label), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        SheetSection {
            if (state.errorKey in spec.keys) {
                SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
                SettingsDivider()
            }
            rows.forEachIndexed { index, key ->
                if (index > 0) SettingsDivider()
                val isNumber = spec.editor == ProfileHermesEditor.Number || key in setOf(
                    "memory.memory_char_limit", "memory.user_char_limit", "compression.target_ratio", "compression.protect_last_n",
                    "curator.interval_hours", "curator.stale_after_days", "curator.archive_after_days",
                    "delegation.max_concurrent_children", "delegation.max_spawn_depth", "sessions.auto_archive_days", "sessions.retention_days",
                )
                val label = if (rows.size == 1) spec.label else ProfileHermesSubfieldLabels[key] ?: key.substringAfterLast('.').replace('_', ' ').replaceFirstChar(Char::uppercase)
                ProfileHermesScalarEditor(key, label, settings, state, writers, number = isNumber,
                    multiline = spec.editor == ProfileHermesEditor.TextArea)
            }
        }
    }
}

@Composable private fun ProfileHermesLinesEditor(
    title: String, key: String, settings: JSONObject, state: NativeHermesSettingsState, writers: ProfileHermesWriters,
) {
    val managed = profileHermesManaged(state)
    val current = remember(settings) { settings.optJSONArray(key)?.let { array -> (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }.joinToString("\n") }.orEmpty() }
    var edit by rememberHermesFieldEdit(state, key, current) { hermesFieldLines(it).joinToString("\n") == current }
    val text = edit ?: current
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("profile-hermes-sheet:$key")) {
        Text(uiText(title), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        SheetSection {
            if (state.errorKey == key) { SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, ""); SettingsDivider() }
            SettingsTextFieldRow(uiText(title), text, { edit = it.takeUnless { it == current } }, saveLabel = uiText("Save"),
                onSave = { writers.set(key, JSONArray(hermesFieldLines(text))) },
                dirty = text != current, enabled = !state.busy && !managed, singleLine = false,
                fieldTestTag = "profile-hermes-field:$key", saveTestTag = "profile-hermes-save:$key")
            if (managed) { SettingsDivider(); SettingsValueRow(uiText("Set by your admin")) }
        }
    }
}

@Composable private fun ProfileHermesBlocklistEditor(
    settings: JSONObject, state: NativeHermesSettingsState, writers: ProfileHermesWriters,
) {
    val managed = profileHermesManaged(state)
    val block = settings.optJSONObject("security.website_blocklist") ?: JSONObject()
    val current = remember(settings) { block.optJSONArray("domains")?.let { array -> (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }.joinToString("\n") }.orEmpty() }
    var edit by rememberHermesFieldEdit(state, "security.website_blocklist", current) { hermesFieldLines(it).joinToString("\n") == current }
    val text = edit ?: current
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("profile-hermes-sheet:website-blocklist")) {
        Text(uiText("Private addresses and blocked sites"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        if (state.errorKey in setOf("security.allow_private_urls", "security.website_blocklist")) SheetSection {
            SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
        }
        SheetSection {
            SettingsSwitchRow(uiText("Allow private addresses"), settings.optBoolean("security.allow_private_urls"),
                { writers.set("security.allow_private_urls", it) }, enabled = !state.busy && !managed)
            SettingsDivider()
            if (block.has("enabled")) {
                // The switch sends only the switch: Hermes deep-merges the block, so an unsaved draft stays unsaved.
                SettingsSwitchRow(uiText("Blocked sites"), block.optBoolean("enabled"),
                    { writers.set("security.website_blocklist", JSONObject().put("enabled", it)) }, enabled = !state.busy && !managed)
                SettingsDivider()
            }
            SettingsTextFieldRow(uiText("Blocked sites"), text, { edit = it.takeUnless { it == current } }, saveLabel = uiText("Save"),
                onSave = { writers.set("security.website_blocklist", JSONObject().put("domains", JSONArray(hermesFieldLines(text)))) },
                dirty = text != current, enabled = !state.busy && !managed, singleLine = false)
        }
    }
}

@Composable private fun ProfileHermesMoaSheet(
    spec: ProfileHermesSettingSpec, settings: JSONObject, state: NativeHermesSettingsState,
    groups: List<JSONObject>, catalogLoaded: Boolean?, writers: ProfileHermesWriters,
) {
    val managed = profileHermesManaged(state)
    val presets = settings.optJSONObject("moa.presets")
    val presetNames = remember(settings) { presets?.keys()?.asSequence()?.toList().orEmpty() }
    var pickedTask by rememberSaveable(spec.id, state.profile) { mutableStateOf("") }
    if (pickedTask.isNotBlank()) {
        Column(Modifier.fillMaxWidth()) {
            SheetSection {
                SettingsActionRow(uiText("Back"), { pickedTask = "" }, value = uiText(profileHelperTaskLabel(pickedTask)))
            }
            val opened = pickedTask
            ProfileHermesModelPickerSheet(settings, state, groups, catalogLoaded, profileHelperTaskLabel(opened), opened, writers.at { pickedTask == opened }.model)
        }
        return
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("profile-hermes-sheet:moa")) {
        Text(uiText("Mixture of agents"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        if (state.errorKey in setOf("moa.default_preset", "moa.save_traces", "moa.privacy_filter")) SheetSection {
            SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
        }
        SheetSection {
            if (presetNames.isNotEmpty()) {
                SettingsChoiceRow(uiText("Preset"), settings.optString("moa.default_preset"), presetNames, { writers.set("moa.default_preset", it) },
                    enabled = !state.busy && !managed, style = ChoiceStyle.Menu)
                SettingsDivider()
            }
            SettingsSwitchRow(uiText("Save run details"), settings.optBoolean("moa.save_traces"), { writers.set("moa.save_traces", it) },
                enabled = !state.busy && !managed)
            SettingsDivider()
            SettingsChoiceRow(uiText("Shared details"), settings.optString("moa.privacy_filter"), listOf("", "display", "full"),
                { writers.set("moa.privacy_filter", it) }, optionLabels = mapOf("" to "Off", "display" to "Display only", "full" to "Full details"),
                enabled = !state.busy && !managed, style = ChoiceStyle.Menu)
            if (presetNames.isNotEmpty()) {
                SettingsDivider(); SettingsValueRow(uiText("Presets"), value = presetNames.joinDots())
            }
            listOf("moa_reference", "moa_aggregator").forEach { task ->
                val binding = profileHermesModelBinding(task)!!
                SettingsDivider()
                SettingsNavRow(uiText(profileHelperTaskLabel(task)), { pickedTask = task }, icon = Icons.Rounded.Memory,
                    value = if (managed) uiText("Set by your admin") else profileModelDisplay(settings, binding, groups, catalogLoaded),
                    enabled = !state.busy && !managed, testTag = "profile-hermes-moa-model:$task")
            }
        }
    }
}

@Composable private fun ProfileHermesTtsSheet(settings: JSONObject, state: NativeHermesSettingsState, writers: ProfileHermesWriters) {
    val managed = profileHermesManaged(state)
    val provider = settings.optString("tts.provider")
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("profile-hermes-sheet:tts")) {
        Text(uiText("Hermes voice"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        if (state.errorKey.startsWith("tts.")) SheetSection {
            SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
        }
        SheetSection {
            SettingsChoiceRow(uiText("Voice service"), provider, ProfileHermesTtsProviders, { writers.setTtsProvider(it) },
                enabled = !state.busy && !managed, style = ChoiceStyle.Menu)
            listOf("voice", "voice_id", "model", "model_id").forEach { field ->
                val key = "tts.$field"
                if (settings.has(key) && settings.opt(key) !is JSONObject && settings.opt(key) != JSONObject.NULL) {
                    SettingsDivider()
                    ProfileHermesScalarEditor(key, ProfileHermesSubfieldLabels[key] ?: field.replace('_', ' ').replaceFirstChar(Char::uppercase), settings, state, writers)
                }
            }
        }
    }
}

/** Hermes may fill a fallback entry with a base_url, a key or api_mode, which the phone never sees: writing the list
 * back whole would delete them, so one such row keeps the sheet read-only. */
internal fun profileFallbacksAreCustom(items: JSONArray?): Boolean =
    items != null && (0 until items.length()).any { items.optJSONObject(it)?.optBoolean("custom") == true }

@Composable private fun ProfileHermesFallbackSheet(
    settings: JSONObject, state: NativeHermesSettingsState, groups: List<JSONObject>, catalogLoaded: Boolean?, writers: ProfileHermesWriters,
) {
    val managed = profileHermesManaged(state)
    var query by rememberSaveable(state.profile) { mutableStateOf("") }
    val items = settings.optJSONArray("fallback_providers")
    val custom = profileFallbacksAreCustom(items)
    Column(Modifier.fillMaxWidth().fillMaxHeight(0.88f).testTag("profile-hermes-sheet:fallbacks")) {
        Text(uiText("Backup models"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        if (state.errorKey == "fallback_providers") SheetSection {
            SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
        }
        SheetSection {
            if (items == null || items.length() == 0) SettingsValueRow(uiText("No model"))
            else for (index in 0 until items.length()) {
                val row = items.optJSONObject(index) ?: continue
                if (index > 0) SettingsDivider()
                if (custom) {
                    SettingsValueRow(readableModelName(row.optString("model")), value = uiText("On your computer"))
                } else SettingsActionRow(readableModelName(row.optString("model")), {
                    val next = JSONArray()
                    for (keep in 0 until items.length()) if (keep != index) items.optJSONObject(keep)?.let(next::put)
                    writers.set("fallback_providers", next)
                }, value = uiText("Remove"), enabled = !state.busy && !managed)
            }
        }
        if (!custom) ModelPickerBody(
            catalogGroups = groups, selectedProvider = "", selectedModel = "", query = query, onQuery = { query = it },
            enabled = !state.busy && !managed, sameAsMain = false, loaded = catalogLoaded,
            tagPrefix = "profile-fallback-model", onRetry = writers.model.refresh?.let { retry -> { retry(false) } },
            onPick = { provider, model ->
                val next = JSONArray()
                if (items != null) for (index in 0 until items.length()) items.optJSONObject(index)?.let(next::put)
                next.put(JSONObject().put("provider", provider).put("model", model))
                writers.set("fallback_providers", next)
            },
        )
    }
}

@Composable private fun ProfileHermesReasoningSheet(
    spec: ProfileHermesSettingSpec, settings: JSONObject, state: NativeHermesSettingsState,
    groups: List<JSONObject>, writers: ProfileHermesWriters,
) {
    val managed = profileHermesManaged(state)
    val key = spec.keys.firstOrNull().orEmpty()
    val selected = settings.optString(key)
    val main = settings.optString("model.provider") to settings.optString("model.default")
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 24.dp).testTag("profile-hermes-sheet:${spec.id}")) {
        Text(uiText(spec.label), Modifier.padding(vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        SettingsSection {
            if (state.errorKey == key) { SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, ""); SettingsDivider() }
            Box(Modifier.padding(16.dp)) {
                ReasoningChoice(remember(groups, main) { profileHermesReasoningStops(groups, main, main) }, selected, enabled = !state.busy && !managed,
                    defaultLabel = uiText("Model's default"),
                    showMeter = false,
                    onPick = { value -> writers.set(key, if (value.isBlank()) JSONObject.NULL else value) })
            }
        }
    }
}

@Composable private fun ProfileHermesTimeZoneSheet(
    settings: JSONObject, state: NativeHermesSettingsState, writers: ProfileHermesWriters,
) {
    val managed = profileHermesManaged(state)
    val current = settings.optString("timezone")
    val phone = remember { ZoneId.systemDefault().id }
    val namer = rememberScheduleZoneNamer()
    var query by rememberSaveable(state.profile) { mutableStateOf("") }
    // 457: a running Hermes keeps the zone it started with, so the sheet stays open after a pick and says so.
    var before by rememberSaveable(state.profile) { mutableStateOf<String?>(null) }
    val pick = { zone: String -> if (before == null) before = current; writers.set("timezone", zone) }
    val zones by produceState(emptyList<String>()) {
        value = withContext(Dispatchers.Default) {
            ZoneId.getAvailableZoneIds().sortedWith(compareBy { scheduleZoneCity(it).lowercase(Locale.getDefault()) })
        }
    }
    val matched = remember(zones, query) {
        zones.filter { query.isBlank() || it.contains(query, ignoreCase = true) || scheduleZoneCity(it).contains(query, ignoreCase = true) }.take(120)
    }
    Column(Modifier.fillMaxWidth().fillMaxHeight(0.88f).testTag("profile-hermes-sheet:time-zone")) {
        Text(uiText("Time zone"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        SheetSection {
            if (state.errorKey == "timezone") { SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, ""); SettingsDivider() }
            SettingsValueRow(uiText("Time zone"), value = if (current.isBlank()) uiText("Computer's clock") else namer(current))
            if (before != null && before != current) {
                SettingsDivider()
                SettingsValueRow(uiText("Restart Hermes to finish"), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            }
            if (current != phone) {
                SettingsDivider()
                SettingsActionRow(uiText("Use this phone's time zone"), { pick(phone) }, enabled = !state.busy && !managed)
            }
            // 457: an empty zone is Hermes' own way of saying "the clock of the computer I run on".
            if (current.isNotBlank()) {
                SettingsDivider()
                SettingsActionRow(uiText("Use the computer's clock"), { pick("") }, enabled = !state.busy && !managed)
            }
        }
        SettingsSearchField(query, { query = it }, uiText("Search time zones"), Modifier.padding(horizontal = 16.dp, vertical = 4.dp), testTag = "profile-time-zone-search")
        SettingsList(Modifier.weight(1f).fillMaxWidth()) {
            if (matched.isEmpty()) item { SettingsSection { SettingsEmpty(uiText("No matching time zones"), Icons.Rounded.Schedule) } }
            matched.forEach { zone -> item(key = "zone:$zone") {
                SettingsSection {
                    SettingsNavRow(namer(zone), { pick(zone) }, value = scheduleZoneCity(zone),
                        selected = zone == current, enabled = !state.busy && !managed, testTag = "profile-time-zone:$zone")
                }
            } }
        }
    }
}

@Composable private fun ProfileHermesKanbanSheet(
    spec: ProfileHermesSettingSpec, settings: JSONObject, state: NativeHermesSettingsState, groups: List<JSONObject>, catalogLoaded: Boolean?,
    writers: ProfileHermesWriters,
) {
    var task by rememberSaveable(spec.id, state.profile) { mutableStateOf("") }
    if (task.isBlank()) Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp).testTag("profile-hermes-sheet:kanban")) {
        Text(uiText(spec.label), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        SheetSection {
            SettingsNavRow(uiText("Board sorting"), { task = "triage_specifier" }, icon = Icons.Rounded.Memory,
                value = profileModelDisplay(settings, profileHermesModelBinding("triage_specifier")!!, groups, catalogLoaded))
            SettingsDivider()
            SettingsNavRow(uiText("Board tasks"), { task = "kanban_decomposer" }, icon = Icons.Rounded.Memory,
                value = profileModelDisplay(settings, profileHermesModelBinding("kanban_decomposer")!!, groups, catalogLoaded))
        }
    } else {
        Column(Modifier.fillMaxWidth()) {
            SheetSection {
                SettingsActionRow(uiText("Back"), { task = "" }, value = uiText(profileHelperTaskLabel(task)))
            }
            val opened = task
            ProfileHermesModelPickerSheet(settings, state, groups, catalogLoaded, profileHelperTaskLabel(opened), opened, writers.at { task == opened }.model)
        }
    }
}

@Composable internal fun ProfileHermesSettingSheet(
    spec: ProfileHermesSettingSpec, settings: JSONObject, state: NativeHermesSettingsState,
    groups: List<JSONObject>, catalogLoaded: Boolean?, writers: ProfileHermesWriters,
) {
    when (spec.editor) {
        ProfileHermesEditor.Model -> ProfileHermesModelPickerSheet(settings, state, groups, catalogLoaded, spec.label, spec.modelTask, writers.model)
        ProfileHermesEditor.KanbanModels -> ProfileHermesKanbanSheet(spec, settings, state, groups, catalogLoaded, writers)
        ProfileHermesEditor.FallbackModels -> ProfileHermesFallbackSheet(settings, state, groups, catalogLoaded, writers)
        ProfileHermesEditor.Reasoning -> ProfileHermesReasoningSheet(spec, settings, state, groups, writers)
        ProfileHermesEditor.TimeZone -> ProfileHermesTimeZoneSheet(settings, state, writers)
        ProfileHermesEditor.Moa -> ProfileHermesMoaSheet(spec, settings, state, groups, catalogLoaded, writers)
        ProfileHermesEditor.Tts -> ProfileHermesTtsSheet(settings, state, writers)
        ProfileHermesEditor.VoiceNotes -> ProfileHermesSimpleSheet(spec, settings, state, writers)
        ProfileHermesEditor.Website -> ProfileHermesBlocklistEditor(settings, state, writers)
        ProfileHermesEditor.TextArea -> if (spec.keys == listOf("command_allowlist") || spec.keys == listOf("approvals.deny"))
            ProfileHermesLinesEditor(spec.label, spec.keys.single(), settings, state, writers)
        else ProfileHermesSimpleSheet(spec, settings, state, writers)
        ProfileHermesEditor.Number, ProfileHermesEditor.Text,
        ProfileHermesEditor.CompositeNumbers, ProfileHermesEditor.CompositeText, ProfileHermesEditor.CompositeBoolNumber -> ProfileHermesSimpleSheet(spec, settings, state, writers)
        ProfileHermesEditor.ReadOnly -> Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Text(uiText(spec.label), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
            SheetSection {
                val current = spec.keys.firstOrNull()?.let { settings.opt(it) }
                SettingsValueRow(uiText(spec.label), value = when (current) {
                    is JSONObject -> current.length().toString()
                    is JSONArray -> current.length().toString()
                    else -> current?.toString().orEmpty()
                })
            }
        }
        ProfileHermesEditor.Bool, ProfileHermesEditor.Choice, ProfileHermesEditor.HelperEffort, ProfileHermesEditor.Reset -> Unit
    }
}
