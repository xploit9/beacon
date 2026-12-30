package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.content.SharedPreferences
import androidx.compose.runtime.Composable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.tasks.ScheduleFormat
import org.json.JSONArray
import org.json.JSONObject

internal data class ModelChoice(val providerId: String, val modelId: String)

internal const val MaxModelRecents = 12

internal data class ModelPickerMemory(
    val recent: List<ModelChoice> = emptyList(),
    val pinned: List<ModelChoice> = emptyList(),
) {
    fun remembering(choice: ModelChoice): ModelPickerMemory = copy(
        recent = (listOf(choice) + recent.filterNot { it == choice }).take(MaxModelRecents),
    )

    fun withPinned(choice: ModelChoice, on: Boolean): ModelPickerMemory = copy(
        pinned = when {
            !on -> pinned.filterNot { it == choice }
            choice in pinned -> pinned
            else -> pinned + choice
        },
    )

    fun isPinned(choice: ModelChoice): Boolean = choice in pinned
}

internal class ModelPickerMemoryStore(
    private val key: String,
    private val read: (String) -> String?,
    private val write: (String, String) -> Unit,
) {
    fun load(): ModelPickerMemory = decodeModelPickerMemory(read(key))

    fun save(memory: ModelPickerMemory) {
        write(key, encodeModelPickerMemory(memory))
    }
}

internal fun encodeModelPickerMemory(memory: ModelPickerMemory): String =
    JSONObject()
        .put("recent", encodeModelChoices(memory.recent))
        .put("pinned", encodeModelChoices(memory.pinned))
        .toString()

private fun encodeModelChoices(choices: List<ModelChoice>): JSONArray =
    JSONArray().apply {
        choices.forEach { choice ->
            put(JSONArray().put(choice.providerId).put(choice.modelId))
        }
    }

internal fun decodeModelPickerMemory(raw: String?): ModelPickerMemory {
    val root = runCatching { JSONObject(raw.orEmpty()) }.getOrNull() ?: return ModelPickerMemory()
    return ModelPickerMemory(
        recent = decodeModelChoices(root.optJSONArray("recent")).take(MaxModelRecents),
        pinned = decodeModelChoices(root.optJSONArray("pinned")),
    )
}

private fun decodeModelChoices(rows: JSONArray?): List<ModelChoice> {
    if (rows == null) return emptyList()
    val choices = ArrayList<ModelChoice>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONArray(index) ?: continue
        val provider = row.optString(0).trim()
        val model = row.optString(1).trim()
        if (provider.isNotBlank() && model.isNotBlank()) choices += ModelChoice(provider, model)
    }
    return choices.distinct()
}

internal data class ModelGroup(
    val providerId: String,
    val label: String,
    val group: JSONObject,
    val models: List<JSONObject>,
)

internal data class ModelPickerMenu(
    val pinned: List<ModelChoice>,
    val recent: List<ModelChoice>,
    val groups: List<ModelGroup>,
) {
    fun group(choice: ModelChoice): ModelGroup? =
        groups.firstOrNull { it.providerId == choice.providerId }

    fun model(choice: ModelChoice): JSONObject? =
        group(choice)
            ?.models
            ?.firstOrNull { it.string("id") == choice.modelId }
}

internal fun modelPickerMenu(
    catalogGroups: List<JSONObject>,
    memory: ModelPickerMemory,
    query: String,
    currentProvider: String,
    selectedId: String,
): ModelPickerMenu {
    val terms = if (query.isBlank()) emptyList() else settingsSearchTerms(query).toList()
    val groups = catalogGroups.map { group ->
        val providerId = group.string("provider_id")
        val provider = group.string("provider", group.string("label", providerId))
        val listed = (group.rows("models") + group.rows("extra_models")).distinctBy { it.string("id") }
        val models = if (terms.isEmpty()) listed else listed.filter {
            terms.matchesFields(provider, it.string("id"), it.string("label"))
        }
        ModelGroup(
            providerId = providerId,
            label = shortProviderLabel(provider),
            group = group,
            models = pinSelectedModel(models, selectedId, providerId == currentProvider),
        )
    }.filter { it.models.isNotEmpty() }.sortedBy { it.providerId != currentProvider }
    if (memory.pinned.isEmpty() && memory.recent.isEmpty()) return ModelPickerMenu(emptyList(), emptyList(), groups)
    val available = buildSet {
        for (group in groups) for (model in group.models) add(ModelChoice(group.providerId, model.string("id")))
    }
    return ModelPickerMenu(
        pinned = memory.pinned.filter { it in available },
        recent = memory.recent.filter { it in available },
        groups = groups,
    )
}

internal class ModelPickerHistory(prefs: () -> SharedPreferences, private val jobs: CoroutineScope) {
    private val prefs by lazy(prefs)
    private val mutex = Mutex()
    private val memory = MutableStateFlow<Map<String, ModelPickerMemory>>(emptyMap())
    val state = memory.asStateFlow()

    private fun store(key: String) = ModelPickerMemoryStore(
        key,
        read = { prefs.getString(it, null) },
        write = { name, value -> prefs.edit().putString(name, value).apply() },
    )

    fun open(key: String) = update(key)
    fun rememberPick(key: String, choice: ModelChoice) = update(key) { it.remembering(choice) }
    fun togglePin(key: String, choice: ModelChoice) = update(key) { it.withPinned(choice, !it.isPinned(choice)) }

    /** Row 467: a renamed profile keeps its pinned and recent models. */
    fun rename(old: String, new: String, late: Boolean) = jobs.launch {
        mutex.withLock {
            // A late move leaves what the new name has by now.
            if (late && withContext(Dispatchers.IO) { prefs.contains(new) }) return@withLock
            val kept = withContext(Dispatchers.IO) { (memory.value[old] ?: store(old).load()).also { store(new).save(it); prefs.edit().remove(old).apply() } }
            memory.value = memory.value - old + (new to kept)
        }
    }

    private fun update(key: String, change: ((ModelPickerMemory) -> ModelPickerMemory)? = null) = jobs.launch {
        mutex.withLock {
            val known = memory.value[key]
            if (known != null && change == null) return@withLock
            val updated = withContext(Dispatchers.IO) {
                val store = store(key)
                val previous = known ?: store.load()
                change?.invoke(previous)?.also(store::save) ?: previous
            }
            memory.value = memory.value + (key to updated)
        }
    }
}

@Composable
internal fun ModelMemorySection(
    title: String,
    testTag: String,
    choices: List<ModelChoice>,
    menu: ModelPickerMenu,
    memory: ModelPickerMemory,
    format: ScheduleFormat,
    selectedProvider: String,
    selectedId: String,
    enabled: Boolean,
    onPin: (ModelChoice) -> Unit,
    onPick: (ModelChoice) -> Unit,
) {
    if (choices.isEmpty()) return
    SettingsSection(title = uiText(title), testTag = testTag) {
        choices.forEachIndexed { index, choice ->
            val model = menu.model(choice) ?: return@forEachIndexed
            val group = menu.group(choice) ?: return@forEachIndexed
            if (index > 0) SettingsDivider()
            PickerChoiceRow(
                model, group.group, choice, format, choice.providerId == selectedProvider && choice.modelId == selectedId,
                enabled, "model-memory:$testTag:${choice.providerId}:${choice.modelId}", memory.isPinned(choice),
                { onPin(choice) }, { onPick(choice) }, group.label,
            )
        }
    }
}

@Composable
internal fun PickerChoiceRow(
    model: JSONObject,
    group: JSONObject,
    choice: ModelChoice,
    format: ScheduleFormat,
    selected: Boolean,
    enabled: Boolean,
    tag: String,
    pinned: Boolean,
    onPin: () -> Unit,
    onPick: () -> Unit,
    providerLabel: String = "",
) {
    val title = modelTitle(model.string("label"), choice.modelId)
    val cooled = pickerCooldown(group, choice.modelId)
    val reset = cooled?.let { uiText("Cooled until {0}").replace("{0}", pickerResetClock(it, format)) }.orEmpty()
    val subtitle = listOf(modelSubtitle(title, choice.modelId), providerLabel, reset).filter(String::isNotBlank).joinDots()
    ModelRow(title, subtitle, selected, enabled, tag, dimmed = cooled != null, pinned = pinned, onPin = onPin, onPick = onPick)
}
