package dev.hermes.android.data

import org.json.JSONObject

internal data class NativeLearningNodeDetail(val label: String, val content: String)

internal fun learningNodeEditBody(id: String, content: String, profile: String): JSONObject =
    JSONObject().put("id", id).put("content", content).put("profile", profile)

internal fun learningNodeDeleteBody(id: String, profile: String): JSONObject =
    JSONObject().put("id", id).put("profile", profile)

internal fun learningSkillRestoreBody(name: String): JSONObject = JSONObject().put("name", name)

internal fun learningMutationSucceeded(response: JSONObject): Boolean = response.opt("ok") == true

internal fun parseLearningNodeDetail(response: JSONObject): NativeLearningNodeDetail? {
    if (!learningMutationSucceeded(response)) return null
    val label = response.opt("label") as? String ?: return null
    val content = response.opt("content") as? String ?: return null
    return NativeLearningNodeDetail(label.take(200), content)
}

internal suspend fun loadLearningNode(client: BeaconClient, id: String, profile: String): NativeLearningNodeDetail? =
    parseLearningNodeDetail(client.nativeRequest(LEARNING_NODE_PATH, "GET", params = mapOf("id" to id, "profile" to profile)))

internal suspend fun saveLearningNode(client: BeaconClient, id: String, profile: String, content: String): Boolean =
    learningMutationSucceeded(client.nativeRequest(LEARNING_NODE_PATH, "PUT", body = learningNodeEditBody(id, content, profile)))

internal suspend fun deleteLearningNode(client: BeaconClient, id: String, profile: String): Boolean =
    learningMutationSucceeded(client.nativeRequest(LEARNING_NODE_PATH, "DELETE", body = learningNodeDeleteBody(id, profile)))

internal suspend fun restoreLearningSkill(client: BeaconClient, name: String): Boolean =
    learningMutationSucceeded(client.nativeRequest(LEARNING_RESTORE_PATH, "POST", body = learningSkillRestoreBody(name)))
