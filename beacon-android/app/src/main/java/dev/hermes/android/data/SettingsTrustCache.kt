package dev.hermes.android.data

import org.json.JSONArray
import org.json.JSONObject

/** Settings keeps the fields its rows display. Credentials, skill documents and raw action replies stay live. */
internal val projectedSettingsTrustReads: Map<String, (JSONObject) -> JSONObject> = mapOf(
    "/api/skills/hub/sources" to { answer ->
        skillHubCacheValue(answer, "featured").put("sources", JSONArray(parseSkillHubSources(answer).map { (id, label) ->
            JSONObject().put("id", id).put("label", label)
        }))
    },
    "/api/skills/hub/official" to { skillHubCacheValue(it, "skills") },
    "/api/skills/hub/updates" to { skillHubCacheValue(it, "updates") },
)

internal fun settingsTrustCacheValue(path: String, answer: JSONObject): JSONObject =
    projectedSettingsTrustReads[path]?.invoke(answer) ?: answer

private fun skillHubCacheValue(answer: JSONObject, key: String): JSONObject =
    JSONObject().put(key, JSONArray(parseSkillHubEntries(answer, key).map {
        JSONObject().put("name", it.name).put("description", it.description).put("source", it.source)
            .put("identifier", it.identifier).put("installed", it.installed)
    }))
