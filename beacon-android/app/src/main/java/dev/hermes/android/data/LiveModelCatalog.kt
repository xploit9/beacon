package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.shallowCopy
import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal const val MODEL_CATALOG_PATH = "/api/models"
/** On a kept model list whose last read failed; true when he had asked for that read. */
internal const val MODEL_READ_FAILED = "_read_failed"
/** Only the in-memory screen gets this mark; the cached inventory is still a good quick answer. */
internal fun JSONObject.withLiveModelFailure(failed: Boolean): JSONObject =
    if (failed) shallowCopy().put(MODEL_READ_FAILED, true) else this

internal fun modelCatalogueAfterLiveRead(record: JSONObject): JSONObject = record.shallowCopy().apply {
    remove(MODEL_READ_FAILED); remove("_error"); remove("_status")
}

internal val MODEL_LIVE_AGE = TimeUnit.MINUTES.toMillis(10)
internal val MODEL_STARTUP_AGE = TimeUnit.HOURS.toMillis(6)
private val NEW_AGE = TimeUnit.DAYS.toMillis(14)

internal fun modelRefreshDue(now: Long, lastLive: Long, attempt: Long?, startup: Boolean): Boolean {
    val age = if (startup) MODEL_STARTUP_AGE else MODEL_LIVE_AGE
    return (lastLive == 0L || now - lastLive !in 0 until age) && (attempt == null || now - attempt !in 0 until age)
}

internal fun modelOptionsProjection(result: JSONObject): JSONObject = result.put("groups", JSONArray(result.rows("providers").map { group ->
    json("provider_id" to group.string("slug"), "provider" to group.string("name"), "is_current" to group.optBoolean("is_current"),
        "aliases" to (group.optJSONArray("aliases") ?: JSONArray()),
        "models" to JSONArray(group.optJSONArray("models")?.strings().orEmpty().map { json("id" to it, "label" to it) })).apply {
        for (key in listOf("capabilities", "pricing", "featured_models", "usage", "plan_usage", "limit", "usage_multipliers", "usage_free_models")) {
            if (group.has(key) && !group.isNull(key)) put(key, group.opt(key))
        }
    }
}))

internal fun modelCatalogUpdate(previous: JSONObject?, answer: JSONObject, now: Long, live: Boolean): JSONObject {
    val earlier = previous?.rows("groups")?.associateBy { it.string("provider_id") }.orEmpty()
    for (group in answer.rows("groups")) {
        val before = earlier[group.string("provider_id")]?.rows("models")?.associateBy { it.string("id") }.orEmpty()
        for (model in group.rows("models")) {
            val id = model.string("id")
            val firstSeen = before[id]?.optLong("_new_at")?.takeIf { it > 0 && now - it in 0 until NEW_AGE }
                ?: now.takeIf { previous?.has("groups") == true && id !in before }
            if (firstSeen != null) model.put("_new_at", firstSeen)
        }
    }
    return answer.put("_live_at", if (live) now else previous?.optLong("_live_at") ?: 0L)
}

internal fun isNewCatalogModel(model: JSONObject, now: Long = System.currentTimeMillis()): Boolean =
    model.optLong("_new_at").let { it > 0 && now - it in 0 until NEW_AGE }
