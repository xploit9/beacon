package dev.hermes.android.tasks

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.ui.currentPickerProvider
import dev.hermes.android.ui.modelReasoningInventory
import dev.hermes.android.ui.reasoningFacts
import dev.hermes.android.ui.reasoningLevelStops
import org.json.JSONObject

/** Raw effort ids: blank is Same as chat, and offered=false keeps a saved level visible. */
internal data class ScheduleEffortOption(val id: String, val offered: Boolean = true)

internal const val SCHEDULE_EFFORT_FIELD = "_effort_choice"

internal fun scheduleEffortOptions(
    models: JSONObject?,
    pickedProvider: String,
    pickedModel: String,
    savedEffort: String,
): List<ScheduleEffortOption> {
    val inventory = models ?: JSONObject()
    val provider = if (pickedModel.isBlank()) inventory.string("provider") else pickedProvider
    val model = if (pickedModel.isBlank()) inventory.string("model") else pickedModel
    val groups = inventory.rows("groups")
    val resolvedProvider = currentPickerProvider(groups, provider, model).ifBlank { provider }
    val group = groups.firstOrNull { it.string("provider_id").ifBlank { it.string("provider") } == resolvedProvider }
    val capabilities = modelReasoningInventory(group, model)
    val facts = reasoningFacts(null, capabilities)
    val declared = facts.options.map { it.trim().lowercase() }.filter(String::isNotBlank).distinct()
    val saved = savedEffort.trim().lowercase()
    // The chat picker's own list: one stop per offered level in Hermes' order; an unoffered saved level stays visible below.
    val offered = reasoningLevelStops(declared, facts.declared, facts.canDisable)
    val missing = if (saved.isNotBlank() && saved !in offered) listOf(ScheduleEffortOption(saved, false)) else emptyList()
    return listOf(ScheduleEffortOption("")) + missing + offered.map { ScheduleEffortOption(it) }
}

internal fun applyScheduleEffort(body: JSONObject, key: String): JSONObject {
    if (!body.has(key)) return body
    val value = body.string(key).trim().lowercase()
    val original = body.optJSONObject("_original")?.string("reasoning_effort")?.trim()?.lowercase().orEmpty()
    body.remove(key)
    when {
        value.isBlank() && original.isNotBlank() -> body.put("reasoning_effort", "")
        value.isBlank() -> body.remove("reasoning_effort")
        else -> body.put("reasoning_effort", value)
    }
    return body
}

/** Hermes' dashboard POST has no effort field, so the pin goes in the follow-up PUT, never this body. */
internal fun scheduleCreatePayload(body: JSONObject): JSONObject = schedulePayload(body).apply {
    remove("reasoning_effort")
    listOf("provider", "model", "name").forEach { if (string(it).isBlank()) remove(it) }
    if (rows("skills").isEmpty() && optJSONArray("skills")?.length() == 0) remove("skills")
}

internal fun scheduleCreatedId(response: JSONObject): String = scheduleIdentity(response.opt("id"))
