package dev.hermes.android.data

import kotlinx.coroutines.delay
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicReference

/** Row 549: one removal runs at a time across the catalogue and the skill's own page. */
class SkillRemoval {
    private val active = AtomicReference<Any?>(null)
    fun start(token: Any): Boolean = active.compareAndSet(null, token)
    fun done(token: Any) { active.compareAndSet(token, null) }
}

internal class NativeSkillsHubClient(private val client: BeaconClient) {
    private val profile = client.auth.profile

    private fun scoped(): Map<String, String> {
        require(client.auth.profile == profile) { "Profile changed; reopen Skills hub" }
        return mapOf("profile" to profile)
    }

    suspend fun search(query: String, source: String = "all", limit: Int = 20): JSONObject {
        val params = scoped() + mapOf(
            "q" to query.trim(),
            "source" to source.trim().ifBlank { "all" },
            "limit" to limit.coerceIn(1, 50).toString(),
        )
        return client.nativeGet("/api/skills/hub/search", params)
    }

    suspend fun preview(identifier: String): JSONObject {
        val target = requireIdentifier(identifier)
        return client.nativeGet("/api/skills/hub/preview", scoped() + mapOf("identifier" to target))
    }

    suspend fun install(identifier: String): JSONObject {
        val target = requireIdentifier(identifier)
        return client.nativeGet(
            "/api/skills/hub/install",
            scoped(),
            method = "POST",
            data = JSONObject().put("identifier", target).put("profile", profile),
        )
    }

    suspend fun uninstall(name: String): JSONObject {
        val target = requireSkillName(name)
        return client.nativeGet(
            "/api/skills/hub/uninstall",
            scoped(),
            method = "POST",
            data = JSONObject().put("name", target).put("profile", profile),
        )
    }

    /** Row 549: Hermes' installed map when a removal starts before the refreshed sources answer lands. */
    suspend fun sources(): JSONObject = client.nativeGet("/api/skills/hub/sources", scoped())

    /** Row 549: Hermes' uninstall spawn followed by its action status, shared by the catalogue and the skill's own page. */
    suspend fun uninstallAndWait(name: String, pause: suspend () -> Unit = { delay(1_000) }): Boolean =
        actionSucceeded(uninstall(name), pause)

    suspend fun updateAll(): JSONObject = client.nativeGet(
        "/api/skills/hub/update",
        scoped(),
        method = "POST",
        data = JSONObject().put("profile", profile),
    )

    suspend fun actionSucceeded(spawn: JSONObject, pause: suspend () -> Unit = { delay(1_000) }): Boolean {
        val name = spawn.optString("name")
        val pid = spawn.optLong("pid")
        require(spawn.optBoolean("ok") && name.matches(skillHubActionName) && pid > 0)
        while (true) {
            val status = client.nativeGet("/api/actions/$name/status", scoped() + ("lines" to "1"))
            require(status.optString("name") == name && status.optLong("pid") == pid &&
                status.opt("running") is Boolean) { "Skill action status is unavailable" }
            if (!status.optBoolean("running")) return (status.opt("exit_code") as? Number)?.toInt() == 0
            pause()
        }
    }

    private fun requireIdentifier(value: String): String {
        val trimmed = value.trim()
        require(trimmed.isNotBlank() && trimmed.length <= 240) { "Choose a skill" }
        return trimmed
    }

    private fun requireSkillName(value: String): String {
        val trimmed = value.trim()
        require(trimmed.isNotBlank() && trimmed.length <= 128) { "Choose a skill" }
        return trimmed
    }
}

internal val skillHubActionName = Regex("skills-(?:update|(?:install|uninstall)-[a-z0-9-]{1,48}-[0-9a-f]{8})")
internal val skillHubActionStatusPath = Regex("/api/actions/" + skillHubActionName.pattern + "/status")
internal const val SKILL_REMOVE_FAILED = "Couldn't remove skill"

/** Row 549: the same refusal line for the catalogue and the skill's own page; Hermes' own 409 sentence stays. */
internal fun skillRemoveFailure(error: Throwable): String =
    if (error is ApiFailure && error.status == 409) refusalReason(error) else SKILL_REMOVE_FAILED

internal data class SkillHubEntry(
    val name: String,
    val description: String,
    val source: String,
    val identifier: String,
    val installed: Boolean,
)

internal fun parseSkillHubEntries(response: JSONObject?, arrayKey: String): List<SkillHubEntry> {
    val rows = response?.optJSONArray(arrayKey) ?: return emptyList()
    val installed = response.optJSONObject("installed")
    val legacy = response.optJSONArray("installed")?.let { values ->
        (0 until values.length()).mapNotNullTo(HashSet()) { values.optString(it).trim().takeIf(String::isNotEmpty) }
    }
    val result = ArrayList<SkillHubEntry>()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val identifier = row.optString("identifier").trim().ifBlank { row.optString("name").trim() }
        val name = row.optString("name").trim().ifBlank { identifier }
        if (identifier.isBlank() || name.isBlank()) continue
        result += SkillHubEntry(
            name = name,
            description = row.optString("description").trim(),
            source = row.optString("source").trim(),
            identifier = identifier,
            installed = row.optBoolean("installed") || installed?.has(identifier) == true || legacy?.contains(identifier) == true,
        )
    }
    return result
}

internal fun parseSkillHubSources(response: JSONObject): Map<String, String> {
    val rows = response.optJSONArray("sources") ?: return emptyMap()
    return (0 until rows.length()).mapNotNull { index ->
        val row = rows.optJSONObject(index) ?: return@mapNotNull null
        val id = row.optString("id")
        val label = row.optString("label")
        if (id.isBlank() || label.isBlank()) null else id to label
    }.toMap()
}

/** Row 549: Hermes' lock name for each installed identifier (`installed: {identifier: {name: ...}}`), or null when the answer lacks `installed`. */
internal fun parseInstalledHubNames(response: JSONObject): Map<String, String>? {
    val objectValues = response.optJSONObject("installed")
        ?: return if (response.has("installed")) emptyMap() else null
    return objectValues.keys().asSequence().mapNotNull { identifier ->
        val name = objectValues.optJSONObject(identifier)?.optString("name")?.trim().orEmpty()
        if (identifier.isNotBlank() && name.isNotBlank()) identifier to name else null
    }.toMap()
}

internal data class SkillHubPreview(
    val name: String,
    val description: String,
    val identifier: String,
    val source: String,
    val skillMd: String,
    val installed: Boolean = false,
)

internal fun parseSkillHubPreview(response: JSONObject?): SkillHubPreview? {
    if (response == null) return null
    val identifier = response.optString("identifier").trim()
    val name = response.optString("name").trim()
    if (identifier.isBlank() && name.isBlank()) return null
    return SkillHubPreview(
        name = name.ifBlank { identifier },
        description = response.optString("description").trim(),
        identifier = identifier,
        source = response.optString("source").trim(),
        skillMd = response.optString("skill_md"),
        installed = response.optBoolean("installed"),
    )
}

internal data class SkillHubState(
    val query: String = "",
    val featured: List<SkillHubEntry> = emptyList(),
    val results: List<SkillHubEntry> = emptyList(),
    /** The words [results] answer; blank until a search was answered. */
    val answered: String = "",
    val updates: List<SkillHubEntry> = emptyList(),
    val preview: SkillHubPreview? = null,
    /** Hermes' whole optional catalogue, shown when the index has nothing featured. */
    val official: List<SkillHubEntry> = emptyList(),
    /** Hermes' own name for each source id. */
    val sources: Map<String, String> = emptyMap(),
    /** Row 549: Hermes' installed lock name for each identifier, from the installed map of sources and search answers. */
    val installedNames: Map<String, String> = emptyMap(),
) {
    fun sourceName(id: String): String = sources[id] ?: id

    /** The list shows a search's answer; typed words nobody searched for yet leave the catalogue where it is. */
    val showsResults: Boolean get() = query.isNotBlank() && (results.isNotEmpty() || answered == query.trim())

    fun withQuery(value: String): SkillHubState = if (value.isBlank()) copy(query = value, results = emptyList(), answered = "") else copy(query = value)

    fun browsed(response: JSONObject): SkillHubState =
        copy(featured = parseSkillHubEntries(response, "featured"), sources = parseSkillHubSources(response),
            installedNames = parseInstalledHubNames(response) ?: installedNames)

    fun listed(response: JSONObject): SkillHubState = copy(official = parseSkillHubEntries(response, "skills"))

    fun searched(words: String, response: JSONObject): SkillHubState =
        copy(results = parseSkillHubEntries(response, "results"), answered = words, installedNames = parseInstalledHubNames(response) ?: installedNames)

    fun updated(response: JSONObject): SkillHubState = copy(updates = parseSkillHubEntries(response, "updates"))

    fun previewed(response: JSONObject): SkillHubState = copy(preview = parseSkillHubPreview(response))

    fun setInstalled(identifier: String, installed: Boolean): SkillHubState {
        fun List<SkillHubEntry>.updatedRows() = map { if (it.identifier == identifier) it.copy(installed = installed) else it }
        return copy(
            featured = featured.updatedRows(), results = results.updatedRows(), official = official.updatedRows(),
            preview = preview?.let { if (it.identifier == identifier) it.copy(installed = installed) else it },
            updates = if (installed) updates else updates.filterNot { it.identifier == identifier },
            installedNames = if (installed) installedNames else installedNames - identifier,
        )
    }
}
