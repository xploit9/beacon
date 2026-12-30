package dev.hermes.android.tasks

import dev.hermes.android.phone.joinDots

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import org.json.JSONObject

/**
 * A schedule's model, picked from the profile's own models (round 3, row 430; owner, 14 Dec). The editor had two free-text
 * boxes, Provider and Model, under Advanced, so choosing a model meant typing its exact id. One drop-down replaces them.
 *
 * Hermes stores the two fields together on the job (`cron/jobs.py:1725-1726` normalizes both, `:1790` and `:1864` create them,
 * and `hermes_cli/web_routers/cron.py:58` lists both as updatable), and a job with no model of its own follows the main model
 * (`cron/jobs.py:1864-1865`, `cron/scheduler.py:1551`). So "Same as chat" saves neither field, and any other pick saves both.
 * The provider is the provider *slug* from `/api/model/options`, which is what Hermes' own dashboard sends (`web/src/pages/
 * CronPage.tsx:217-242`) and what the cron scheduler resolves (`cron/scheduler.py:1693`).
 */

/** One entry of the Model drop-down: the two values Hermes stores, and the words the menu shows. */
internal class ScheduleModelOption(val provider: String, val model: String, val label: String)

/** The one field the schedule editor's form carries the pick in; the shape turns it into `provider` and `model`. */
internal const val SCHEDULE_MODEL_FIELD = "_model_choice"

/** The separator inside a drop-down value; neither a provider slug nor a model id carries it. */
internal const val ScheduleModelSeparator = "\u001F"

/** What "Same as chat" saves: no model and no provider, so the job follows the profile's main model. */
internal const val ScheduleModelFollowsChat = ""

/** The value the form holds for one provider and model together. */
internal fun scheduleModelValue(provider: String, model: String): String =
    if (model.isBlank()) ScheduleModelFollowsChat else provider.trim() + ScheduleModelSeparator + model.trim()

/** The provider and model a drop-down value names; both blank for "Same as chat". */
internal fun scheduleModelPick(value: String): Pair<String, String> =
    if (value.isBlank() || !value.contains(ScheduleModelSeparator)) "" to ""
    else value.substringBefore(ScheduleModelSeparator) to value.substringAfter(ScheduleModelSeparator)

/** Configured models only; the saved, unavailable value is displayed separately. */
internal fun scheduleModelOptions(models: JSONObject?, sameAsChat: String, new: String = ""): List<ScheduleModelOption> {
    val listed = (models ?: JSONObject()).rows("groups").flatMap { group ->
        val provider = group.string("provider_id").ifBlank { group.string("provider") }
        if (provider.isBlank()) emptyList() else group.rows("models").mapNotNull { model ->
            val id = model.string("id")
            if (id.isBlank()) null else {
                val name = dev.hermes.android.ui.modelTitle(model.string("label"), id)
                val note = new.takeIf { new.isNotBlank() && dev.hermes.android.data.isNewCatalogModel(model) }
                ScheduleModelOption(provider, id, listOfNotNull(name, group.string("provider").ifBlank { provider }, note).joinDots())
            }
        }
    }.distinctBy { it.provider to it.model }
    return listOf(ScheduleModelOption("", "", sameAsChat)) + listed
}

/** Include a label for an unavailable saved value without adding it to the selectable options. */
internal fun scheduleModelLabels(options: List<ScheduleModelOption>, savedProvider: String, savedModel: String, notSetUp: String): Map<String, String> {
    val labels = options.associate { scheduleModelValue(it.provider, it.model) to it.label }
    val saved = scheduleModelValue(savedProvider, savedModel)
    return if (saved.isNotBlank() && saved !in labels) labels + (saved to joinDots(dev.hermes.android.ui.readableModelName(savedModel), notSetUp)) else labels
}

/** The form body with the drop-down's one value turned into the two fields Hermes stores, and the form's own key dropped. */
internal fun applyScheduleModel(body: JSONObject, key: String): JSONObject {
    val value = body.optString(key)
    body.remove(key)
    val original = body.optJSONObject("_original")
    if (original != null && original.has(key) && value == original.optString(key)) return body
    val (provider, model) = scheduleModelPick(value)
    body.put("provider", provider).put("model", model)
    return body
}
