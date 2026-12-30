package dev.hermes.android.data

import org.json.JSONObject
import dev.hermes.android.core.string
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * One skill's own record from Hermes' usage sidecar (`tools/skill_usage.py`). `/api/skills` sends the activity total but not
 * the figures, the lifecycle word or the two switches, so the Beacon plugin adds them from the same Hermes file (idea 376).
 * A field it did not send stays empty, and the page shows nothing there rather than a zero it made up.
 */
data class NativeSkillUsage(
    val uses: Int = 0,
    val lastPatchedAt: String = "", val createdAt: String = "",
    val createdBy: String = "", val state: String = "active", val pinned: Boolean = false, val locked: Boolean = false,
    val lastUsedAt: String = "",
) {
    /** The newest moment Hermes did anything with this skill: what "Updated 3 h ago" and the Just learned strip read. */
    val newestAt: Long get() = maxOf(dev.hermes.android.core.hermesStampMillis(lastPatchedAt), dev.hermes.android.core.hermesStampMillis(createdAt))
}

data class NativeSkill(
    val name: String, val description: String, val category: String, val enabled: Boolean, val provenance: String,
    val requirements: List<String> = emptyList(), val essential: Boolean = false, val usage: NativeSkillUsage = NativeSkillUsage(),
    /** 375: the text Hermes' newest patch put in, as the plugin kept it; blank when it kept none. */
    val changed: String = "",
    /** The [requirements] that are a missing secret, by their sentence; empty from an older plugin, whose sentence is shown as it is. */
    val secrets: Map<String, MissingSecret> = emptyMap(),
)
/** A secret's [name] and its skill author's own words about it. */
data class MissingSecret(val name: String, val note: String)
data class NativeSkillContent(val name: String, val content: String, val revision: String = "")

/** Uses the dashboard's profile-scoped skill manager, including its write validation. */
class NativeSkills(private val client: BeaconClient) {
    private val profile = client.auth.profile
    var warnings: List<String> = emptyList(); private set
    var snapshot: JSONObject? = null; private set
    private fun scope() = mapOf("profile" to profile).also { require(client.auth.profile == profile) { "Profile changed; reopen Skills" } }

    private suspend fun get(path: String, query: Map<String, String> = emptyMap()): JSONObject {
        // A dashboard restart may briefly return a proxy error. Never replay writes.
        repeat(3) { attempt ->
            try { return client.nativeGet(path, scope() + query) }
            catch (error: ApiFailure) {
                if (error.status !in setOf(502, 503, 504) || attempt == 2) throw error
                kotlinx.coroutines.delay(500L * (attempt + 1))
            }
        }
        error("Skills refresh did not finish")
    }

    suspend fun list(): List<NativeSkill> {
        val response = get("/api/plugins/beacon/mobile/skills")
        // A big installed-skill list is Hermes' JSON, not Compose state: turn it into rows away from the frame.
        val rows = withContext(Dispatchers.Default) { parseNativeSkills(response) }
        snapshot = response
        val notes = response.optJSONArray("warnings")
        warnings = (0 until (notes?.length() ?: 0)).map { notes!!.getString(it) }
        return rows
    }
    suspend fun read(name: String): NativeSkillContent {
        val response = get("/api/plugins/beacon/mobile/skills/content", mapOf("name" to name))
        return document(name, response)
    }
    suspend fun toggle(name: String, enabled: Boolean) {
        scope()
        val result = client.nativeGet("/api/skills/toggle", method = "PUT", data = JSONObject().put("name", name).put("enabled", enabled).put("profile", profile))
        require(result.optBoolean("ok") && result.getString("name") == name && result.getBoolean("enabled") == enabled) { "Skill change was not confirmed; refresh Skills before retrying" }
        // Native toggles echo the request even when an essential skill cannot be disabled.
        require(list().singleOrNull { it.name == name }?.enabled == enabled) { "Hermes did not keep this change. Essential skills cannot be disabled; refresh Skills to see the saved state." }
    }
    suspend fun save(name: String, content: String, revision: String): NativeSkillContent {
        scope()
        require(content.isNotBlank()) { "Skill instructions cannot be empty" }
        require(revision.matches(Regex("[a-f0-9]{64}"))) { "Read the current skill before saving" }
        val result = client.nativeGet("/api/plugins/beacon/mobile/skills/content", method = "PUT", data = JSONObject().put("name", name).put("content", content).put("revision", revision).put("profile", profile))
        require(result.optBoolean("success")) { "Skill save was not confirmed; read the skill before retrying" }
        return if (result.has("document")) document(name, result.getJSONObject("document")) else read(name)
    }

    private fun document(name: String, response: JSONObject): NativeSkillContent {
        require(response.getString("name") == name) { "Skill response does not match selection" }
        return NativeSkillContent(name, response.getString("content"), response.getString("revision"))
    }
    /** Pin keeps the curator from tidying a skill away: the record `/curator pin <name>` writes, on this profile's own home. */
    suspend fun pin(name: String, pinned: Boolean) {
        scope()
        val result = client.nativeGet(PIN_PATH, method = "PUT", data = JSONObject().put("name", name).put("pinned", pinned).put("profile", profile))
        require(result.optBoolean("ok") && result.optBoolean("pinned") == pinned) { "Hermes did not keep this pin" }
    }
    /** Lock stops the agent rewriting a skill: Hermes' own `PUT /api/skills/lock` (hermes_cli/web_routers/skills.py:418). */
    suspend fun lock(name: String, locked: Boolean) {
        scope()
        val result = client.nativeGet("/api/skills/lock", method = "PUT", data = JSONObject().put("name", name).put("locked", locked).put("profile", profile))
        require(result.optBoolean("ok") && result.optBoolean("locked") == locked) { "Hermes did not keep this lock" }
    }
}

/** The plugin's owner-only pin route: Hermes' own record, and the same eligibility gate `hermes curator pin` runs. */
internal const val PIN_PATH = "/api/plugins/beacon/mobile/skills/pin"

internal fun parseSkillUsage(row: JSONObject): NativeSkillUsage {
    val usage = row.optJSONObject("usage") ?: return NativeSkillUsage()
    return NativeSkillUsage(
        uses = usage.optInt("uses").coerceAtLeast(0),
        lastPatchedAt = usage.string("last_patched_at"), createdAt = usage.string("created_at"),
        // A record written before `created_by` existed (or by an older plugin) reads as unknown, not as "made by Hermes".
        createdBy = usage.string("created_by"), state = usage.string("state").ifBlank { "active" },
        pinned = usage.optBoolean("pinned"), locked = usage.optBoolean("locked"), lastUsedAt = usage.string("last_used_at"),
    )
}

internal fun parseNativeSkills(response: JSONObject): List<NativeSkill> {
    val rows = response.getJSONArray("items")
    return (0 until rows.length()).map { index ->
        val row = rows.getJSONObject(index)
        val name = row.getString("name")
        require(name.isNotBlank() && row.get("enabled") is Boolean) { "Missing skill name or enabled state" }
        val requirements = row.getJSONArray("requirements")
        require(row.get("essential") is Boolean) { "Missing essential skill state" }
        NativeSkill(name, row.string("description"), row.string("category"), row.getBoolean("enabled"), row.optString("provenance"),
            (0 until requirements.length()).map { requirements.getString(it) }, row.getBoolean("essential"), parseSkillUsage(row), row.string("changed"),
            row.optJSONObject("missing_secrets")?.let { all -> all.keys().asSequence().associateWith { all.getJSONObject(it).let { part -> MissingSecret(part.string("name"), part.string("note")) } } }.orEmpty())
    }.sortedWith(compareBy({ it.category }, { it.name }))
}
