package dev.hermes.android.data

import dev.hermes.android.core.HermesReasoningLevels
import dev.hermes.android.core.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

internal const val HERMES_SETTINGS_PATH = "/api/plugins/beacon/mobile/hermes-settings"
internal const val HERMES_SETTINGS_CACHE_KEY = "hermes-settings"
internal const val HERMES_SETTING_SAVE_FAILED = "Couldn't save this setting. Try again."
internal const val HERMES_SETTING_MANAGED = "Set by your admin"
internal const val HERMES_RESET_UNDO = "__undo_reset__"
private val hermesProfileId = Regex("[a-z0-9][a-z0-9_-]{0,63}")
private val hermesReservedProfileNames = setOf("hermes", "default", "test", "tmp", "root", "sudo", "active")
private val hermesAuxTasks = listOf(
    "vision", "compression", "approval", "mcp", "title_generation", "review", "voice_chat",
    "triage_specifier", "kanban_decomposer", "profile_describer", "curator",
)
private val hermesHelperPaths = setOf(
    "auxiliary.goal_judge", "auxiliary.memory_query_rewrite", "auxiliary.tts_audio_tags",
    "auxiliary.group_router", "auxiliary.monitor", "auxiliary.moa_reference", "auxiliary.moa_aggregator",
)
private val hermesCfgHelperModelTasks = listOf(
    "goal_judge", "memory_query_rewrite", "tts_audio_tags", "group_router", "monitor",
    "moa_reference", "moa_aggregator",
)
/** Helpers whose rows stand beside "Use main model for all" and which Hermes' own reset leaves out. */
private val hermesHelpersResetSkips = listOf("goal_judge", "memory_query_rewrite", "tts_audio_tags", "group_router", "monitor", "cron")
/** The provider and model such a helper runs on, null while it uses the main model. */
private fun ownHelperModel(settings: JSONObject, task: String): Pair<String, String>? {
    val block = settings.optJSONObject("auxiliary.$task")
    val provider = if (task == "cron") settings.optString("cron.model_provider") else block?.optString("provider").orEmpty()
    val model = if (task == "cron") settings.optString("cron.model") else block?.optString("model").orEmpty()
    return (provider to model).takeIf { model.isNotBlank() || provider !in setOf("", "auto") }
}
private val hermesModelTaskKeys: Map<String, String> = buildMap {
    for (task in hermesAuxTasks) put(task, "auxiliary.$task.provider")
    put("delegation", "delegation.provider")
    put("cron", "cron.model_provider")
    put("background_review", "auxiliary.background_review.provider")
    for (task in hermesCfgHelperModelTasks) put(task, "auxiliary.$task")
}
internal val hermesModelTasks: Set<String> = hermesModelTaskKeys.keys
private val hermesTtsProviders = mapOf(
    "edge" to setOf("voice"),
    "elevenlabs" to setOf("voice_id", "model_id"),
    "openai" to setOf("voice", "model"),
    "gemini" to setOf("voice", "model"),
    "xai" to setOf("voice_id"),
    "mistral" to setOf("voice_id", "model"),
    "minimax" to setOf("voice_id", "model"),
    "kittentts" to setOf("voice", "model"),
    "neutts" to setOf("model"),
    "piper" to setOf("voice"),
    "deepinfra" to setOf("voice", "model"),
)
private val hermesBaseKeys = setOf(
    "model.default", "model.provider", "model.context_length",
    "auxiliary.background_review.enabled", "auxiliary.background_review.provider", "auxiliary.background_review.model",
    "delegation.model", "delegation.provider", "delegation.reasoning_effort",
    "delegation.max_concurrent_children", "delegation.max_spawn_depth", "delegation.subagent_auto_approve",
    "fallback_providers",
    "cron.model", "cron.model_provider", "cron.catch_up_missed", "cron.allow_agent_scheduling",
    "agent.service_tier", "agent.reasoning_effort", "agent.max_turns", "agent.text_verbosity",
    "agent.image_input_mode", "agent.clarify_timeout", "image_gen.model", "video_gen.model",
    "moa.default_preset", "moa.save_traces", "moa.privacy_filter", "moa.presets",
    "display.personality", "display.memory_notifications", "display.show_reasoning", "display.busy_input_mode",
    "display.prompt_suggestions", "display.interim_assistant_messages", "display.background_process_notifications", "display.show_cost",
    "timezone", "goals.max_turns", "personalities", "human_delay.mode",
    "memory.memory_enabled", "memory.user_profile_enabled", "memory.write_approval",
    "memory.memory_char_limit", "memory.user_char_limit", "memory.provider", "memory.nudge_interval",
    "compression.enabled", "compression.threshold", "compression.target_ratio", "compression.protect_last_n",
    "compression.tail_mode", "compression.idle_compact_after_seconds", "prompt_caching.cache_ttl",
    "web.search_backend", "web.extract_backend", "skills.write_approval", "checkpoints.enabled",
    "tools.tool_search.enabled", "terminal.backend", "curator.interval_hours", "curator.stale_after_days",
    "curator.archive_after_days", "approvals.timeout", "approvals.cron_mode", "approvals.smart_policy",
    "command_allowlist", "approvals.deny", "approvals.unattended_mode", "approvals.single_query_mode",
    "streaming.enabled", "tts.provider", "tts.voice", "tts.voice_id", "tts.model", "tts.model_id",
    "stt.enabled", "stt.provider", "stt.local.model", "stt.language", "voice.auto_tts",
    "privacy.redact_pii", "security.redact_secrets", "security.redact_phone_numbers",
    "security.allow_private_urls", "security.website_blocklist", "telemetry.shared_metrics.enabled",
    "sessions.auto_archive", "sessions.auto_archive_days", "sessions.auto_prune", "sessions.retention_days",
    "sessions.show_subagents",
    "auxiliary.title_generation.enabled", "auxiliary.title_generation.model_upgrade_enabled",
    "auxiliary.title_generation.language", "auxiliary.title_generation.prefer_fast_model",
)
private val hermesAuxSlotKeys = hermesAuxTasks.flatMap { task ->
    listOf("provider", "model", "reasoning_effort").map { field -> "auxiliary.$task.$field" }
}.toSet()
internal val hermesSettingKeys: Set<String> = hermesBaseKeys + hermesHelperPaths + hermesAuxSlotKeys
internal val hermesWritableSettingKeys: Set<String> =
    hermesSettingKeys - setOf("moa.presets", "model.default", "model.provider", "personalities")
private val hermesTtsValueKeys = setOf("voice", "voice_id", "model", "model_id")
private val hermesSpecialConfigKeys = hermesHelperPaths + "fallback_providers"
// model_context_length is the dashboard's own scalar for the context size: writing model.context_length over a
// scalar "model: x" drops the model id, which Hermes' _denormalize_config_from_web upgrades instead.
private val hermesDirectConfigKeys = hermesWritableSettingKeys - hermesAuxSlotKeys -
    setOf("display.personality", "tts.voice", "tts.voice_id", "tts.model", "tts.model_id") + "model_context_length"
private val hermesBooleanKeys = setOf(
    "auxiliary.background_review.enabled", "auxiliary.title_generation.enabled",
    "auxiliary.title_generation.model_upgrade_enabled", "auxiliary.title_generation.prefer_fast_model",
    "delegation.subagent_auto_approve", "cron.catch_up_missed", "cron.allow_agent_scheduling",
    "display.show_reasoning", "display.prompt_suggestions", "display.interim_assistant_messages", "display.show_cost",
    "memory.memory_enabled", "memory.user_profile_enabled", "memory.write_approval",
    "compression.enabled", "skills.write_approval", "checkpoints.enabled", "streaming.enabled",
    "stt.enabled", "voice.auto_tts", "privacy.redact_pii", "security.redact_secrets",
    "security.redact_phone_numbers", "security.allow_private_urls", "telemetry.shared_metrics.enabled",
    "sessions.auto_archive", "sessions.auto_prune", "sessions.show_subagents", "moa.save_traces",
)
private val hermesNumberKeys = setOf(
    "model.context_length", "model_context_length", "goals.max_turns", "agent.max_turns", "agent.clarify_timeout",
    "memory.memory_char_limit", "memory.user_char_limit", "memory.nudge_interval",
    "compression.threshold", "compression.target_ratio", "compression.protect_last_n",
    "compression.idle_compact_after_seconds", "curator.interval_hours", "curator.stale_after_days",
    "curator.archive_after_days", "approvals.timeout", "delegation.max_concurrent_children",
    "delegation.max_spawn_depth", "sessions.auto_archive_days", "sessions.retention_days",
)
private val hermesListKeys = setOf("command_allowlist", "approvals.deny")
private val hermesModelPairKeys = setOf(
    setOf("delegation.provider", "delegation.model"),
    setOf("cron.model_provider", "cron.model"),
    setOf("auxiliary.background_review.provider", "auxiliary.background_review.model"),
)
private val hermesSecretKey = Regex(
    "(?i)(?:^|[_-])(?:api[_-]?key|base[_-]?url|credentials?|secrets?|tokens?|passwords?|passwd|cookies?|" +
        "authorization|bearer|csrf|pairing|trace[_-]?dir|private[_-]?key|key[_-]?env)(?:[_-]|$)",
)
private val hermesCamelBoundary = Regex("(?<=[a-z0-9])(?=[A-Z])")
private fun isHermesSecretKey(key: String): Boolean =
    hermesSecretKey.containsMatchIn(hermesCamelBoundary.replace(key, "_"))
private val hermesSafeName = Regex("^[A-Za-z0-9_.-]{1,64}$")
private val hermesProviderId = Regex("[A-Za-z0-9][A-Za-z0-9_.:_-]{0,63}")
private val hermesTtsProviderName = Regex("[a-z0-9][a-z0-9_-]{0,31}")
private val hermesRequestId = Regex("[A-Za-z0-9_.:-]{1,160}")
private object Dropped

internal data class NativeHermesSettingsState(
    val profile: String = "",
    val settings: JSONObject = JSONObject(),
    val loaded: Boolean = false,
    val unavailable: Boolean = false,
    val busy: Boolean = false,
    val saving: String = "",
    val errorKey: String = "",
    val errorStatus: Int? = null,
    val errorDetail: String = "",
)

private sealed interface HermesWrite {
    data class Http(val path: String, val method: String, val body: JSONObject, val params: Map<String, String> = emptyMap()) : HermesWrite
    data class Rpc(val method: String, val params: JSONObject) : HermesWrite
}

private fun copyJson(value: Any?): Any? = when (value) {
    is JSONObject -> JSONObject(value.toString())
    is JSONArray -> JSONArray(value.toString())
    null -> JSONObject.NULL
    else -> value
}

private fun JSONObject.exactKeys(vararg keys: String): Boolean = length() == keys.size && keys.all { has(it) }

private fun validText(value: String, max: Int = 240): Boolean =
    value.length <= max && value.none { it.isISOControl() }

private fun safeModelRef(source: JSONObject?): JSONObject? {
    if (source == null) return null
    val out = JSONObject()
    (source.opt("provider") as? String)?.let { out.put("provider", it) }
    (source.opt("model") as? String)?.let { out.put("model", it) }
    (source.opt("reasoning_effort") as? String)?.takeIf { it.isNotBlank() }?.let { out.put("reasoning_effort", it) }
    return out
}

private fun safeHelper(source: JSONObject?): JSONObject? {
    if (source == null) return null
    val out = JSONObject()
    (source.opt("provider") as? String)?.let { out.put("provider", it) }
    (source.opt("model") as? String)?.let { out.put("model", it) }
    (source.opt("reasoning_effort") as? String)?.takeIf { it.isNotBlank() }?.let { out.put("reasoning_effort", it) }
    if (source.opt("enabled") is Boolean) out.put("enabled", source.optBoolean("enabled"))
    return out
}

private fun safeFallbackModels(value: Any?): JSONArray? {
    val source = value as? JSONArray ?: return null
    return JSONArray().also { out ->
        for (index in 0 until source.length()) {
            val row = source.optJSONObject(index) ?: continue
            val clean = JSONObject()
            (row.opt("provider") as? String)?.let { clean.put("provider", it) }
            (row.opt("model") as? String)?.let { clean.put("model", it) }
            // A Hermes fallback entry may also carry base_url, a key or api_mode, which this projection drops and a
            // whole-list write would delete. Such a row says custom so the sheet stays read-only on the computer.
            if (row.keys().asSequence().any { it != "provider" && it != "model" }) clean.put("custom", true)
            out.put(clean)
        }
    }
}

private fun safeBlocklist(value: Any?): JSONObject? {
    val source = value as? JSONObject ?: return null
    val out = JSONObject()
    if (source.opt("enabled") is Boolean) out.put("enabled", source.optBoolean("enabled"))
    source.optJSONArray("domains")?.let { domains ->
        out.put("domains", JSONArray().also { clean ->
            for (index in 0 until domains.length()) {
                (domains.opt(index) as? String)?.let(clean::put)
            }
        })
    }
    return out
}

private fun safePersonality(value: Any?, depth: Int = 0): Any? = when {
    depth > 3 -> Dropped
    value == null || value == JSONObject.NULL || value is String || value is Boolean || value is Number -> value
    value is JSONArray -> JSONArray().also { out ->
        for (index in 0 until value.length()) {
            val clean = safePersonality(value.opt(index), depth + 1)
            if (clean !== Dropped && clean !is JSONObject && clean !is JSONArray) out.put(clean)
        }
    }
    value is JSONObject -> JSONObject().also { out ->
        for (key in value.keys()) {
            if (!hermesSafeName.matches(key) || isHermesSecretKey(key)) continue
            val clean = safePersonality(value.opt(key), depth + 1)
            if (clean !== Dropped) out.put(key, clean)
        }
    }
    else -> Dropped
}

private fun safeScalar(value: Any?): Any? = when (value) {
    is JSONObject, is JSONArray -> Dropped
    null -> JSONObject.NULL
    else -> value
}

private fun projectMoaPresetMap(presets: JSONObject): JSONObject = JSONObject().also { out ->
    for (name in presets.keys()) {
        if (name.isBlank()) continue
        val preset = presets.optJSONObject(name) ?: continue
        val clean = JSONObject()
        if (preset.opt("enabled") is Boolean) clean.put("enabled", preset.optBoolean("enabled"))
        preset.optJSONArray("reference_models")?.let { refs ->
            clean.put("reference_models", JSONArray().also { array ->
                for (index in 0 until refs.length()) safeModelRef(refs.optJSONObject(index))?.let(array::put)
            })
        }
        safeModelRef(preset.optJSONObject("aggregator"))?.let { clean.put("aggregator", it) }
        out.put(name, clean)
    }
}

internal fun projectHermesSettings(settings: JSONObject): JSONObject {
    val provider = (settings.opt("tts.provider") as? String)
        ?.takeIf(hermesTtsProviderName::matches)
    val ttsFields = provider?.let(hermesTtsProviders::get).orEmpty()
    return JSONObject().also { out ->
        for (key in settings.keys()) {
            val value = settings.opt(key)
            if (key !in hermesSettingKeys) continue
            when {
                key == "tts.provider" -> provider?.let { out.put(key, it) }
                key.startsWith("tts.") -> {
                    val field = key.removePrefix("tts.")
                    if (field !in hermesTtsValueKeys || field !in ttsFields) continue
                    if (value is String) out.put(key, value)
                }
                key == "moa.default_preset" -> (value as? String)?.takeIf { it.isNotBlank() }?.let { out.put(key, it) }
                key == "moa.save_traces" -> if (value is Boolean) out.put(key, value)
                key == "moa.privacy_filter" -> if (value is String) out.put(key, value)
                key == "moa.presets" -> (value as? JSONObject)?.let { out.put(key, projectMoaPresetMap(it)) }
                key in hermesHelperPaths -> (value as? JSONObject)?.let { out.put(key, safeHelper(it)) }
                key == "security.website_blocklist" -> safeBlocklist(value)?.let { out.put(key, it) }
                key in hermesListKeys && value is JSONArray -> out.put(key, JSONArray((0 until value.length()).mapNotNull { value.opt(it) as? String }))
                key == "fallback_providers" -> safeFallbackModels(value)?.let { out.put(key, it) }
                key == "personalities" -> {
                    val clean = safePersonality(value)
                    if (clean !== Dropped) out.put(key, clean)
                }
                key == "model.context_length" && value !is Boolean && value is Number -> out.put(key, value)
                else -> {
                    val clean = safeScalar(value)
                    if (clean !== Dropped) out.put(key, clean)
                }
            }
        }
    }
}

private fun validHelperValue(value: Any?): Boolean {
    val obj = value as? JSONObject ?: return false
    return obj.keys().asSequence().all { it in setOf("provider", "model", "reasoning_effort", "enabled") } &&
        (!obj.has("provider") || obj.opt("provider") is String) &&
        (!obj.has("model") || obj.opt("model") is String) &&
        (!obj.has("reasoning_effort") || obj.isNull("reasoning_effort") ||
            (obj.opt("reasoning_effort") as? String)?.let { it.isNotBlank() && validText(it, 32) } == true) &&
        (!obj.has("enabled") || obj.opt("enabled") is Boolean)
}

private fun validFallbackValue(value: Any?): Boolean {
    val array = value as? JSONArray ?: return false
    for (index in 0 until array.length()) {
        val row = array.optJSONObject(index) ?: return false
        if (!row.exactKeys("provider", "model")) return false
        val provider = row.opt("provider") as? String ?: return false
        val model = row.opt("model") as? String ?: return false
        if (!hermesProviderId.matches(provider) || !validText(model)) return false
    }
    return true
}

private fun validTensorValue(value: Any?): Boolean = when (value) {
    is JSONObject -> false
    is JSONArray -> (0 until value.length()).all {
        val item = value.opt(it)
        item == null || item == JSONObject.NULL || item is String || item is Boolean || item is Number
    }
    null, JSONObject.NULL, is String, is Number, is Boolean -> true
    else -> false
}

private fun acceptedModelEffort(value: Any?): Boolean =
    value == JSONObject.NULL || value == null || (value as? String)?.let { it in HermesReasoningLevels } == true

internal fun hermesModelSetBodyAllowed(body: JSONObject?): Boolean {
    if (body == null) return false
    val keys = body.keys().asSequence().toSet()
    if (listOf("scope", "task", "provider", "model", "profile").any { it !in keys }) return false
    if (body.opt("scope") != "auxiliary") return false
    val task = body.opt("task") as? String ?: return false
    val provider = body.opt("provider") as? String ?: return false
    val model = body.opt("model") as? String ?: return false
    val profile = body.opt("profile") as? String ?: return false
    if (!hermesProfileId.matches(profile)) return false
    if (task == "__reset__") {
        return keys == setOf("scope", "task", "provider", "model", "profile") &&
            provider.isEmpty() && model.isEmpty()
    }
    if (task !in hermesAuxTasks || !hermesProviderId.matches(provider)) return false
    if (!(model.isEmpty() || validText(model))) return false
    if (keys.any { it !in setOf("scope", "task", "provider", "model", "profile", "reasoning_effort", "confirm_expensive_model") }) return false
    if (body.has("reasoning_effort") && !acceptedModelEffort(body.opt("reasoning_effort"))) return false
    if (body.has("confirm_expensive_model") && body.opt("confirm_expensive_model") != true) return false
    return true
}

private fun directConfigLeafAllowed(key: String, value: Any?): Boolean {
    if (key in hermesHelperPaths) return validHelperValue(value)
    if (key == "fallback_providers") return validFallbackValue(value)
    if (key == "security.website_blocklist") return validBlocklistValue(value)
    if (key == "tts.provider") return value is String && value in hermesTtsProviders
    if (key == "moa.default_preset") return value is String && value.isNotBlank() && value.trim() == value && validText(value, 120)
    if (key == "moa.save_traces") return value is Boolean
    if (key == "moa.privacy_filter") return value is String && value in setOf("", "display", "full")
    if (key in hermesListKeys) return value is JSONArray && (0 until value.length()).all { value.opt(it) is String }
    if (key in hermesBooleanKeys) return value is Boolean
    if (key == "tools.tool_search.enabled") return value is Boolean || value == "auto"
    if (key in hermesNumberKeys) return value is Number
    if (key in setOf("approvals.cron_mode", "approvals.unattended_mode", "approvals.single_query_mode")) {
        return value is String && value in setOf("deny", "approve")
    }
    if (key == "agent.service_tier") return value is String && value in setOf("", "normal", "fast", "auto", "cold")
    if (key == "agent.reasoning_effort" || key == "delegation.reasoning_effort") return value is String && (value.isEmpty() || value in HermesReasoningLevels)
    if (key == "agent.text_verbosity") return value is String && value in setOf("", "low", "medium", "high")
    if (key == "agent.image_input_mode") return value is String && value in setOf("auto", "native", "text")
    if (key == "human_delay.mode") return value is String && value in setOf("off", "natural", "custom")
    if (key == "display.memory_notifications") return value is String && value in setOf("off", "on", "verbose")
    if (key == "display.busy_input_mode") return value is String && value in setOf("interrupt", "queue", "steer")
    if (key == "display.background_process_notifications") return value is String && value in setOf("concise", "all", "result", "error", "off")
    if (key == "prompt_caching.cache_ttl") return value is String && value in setOf("auto", "5m", "1h")
    if (key == "compression.tail_mode") return value is String && validText(value, 32)
    if (key == "compression.threshold" || key == "compression.target_ratio") {
        return value is Number && value.toDouble() >= 0.0 && value.toDouble() <= 1.0
    }
    if (key in setOf("platform", "model.default", "model.provider", "cron.model_provider") ||
        key.endsWith(".provider") || key.endsWith(".model")) {
        return value is String && (value.isEmpty() || validText(value))
    }
    return validTensorValue(value)
}

private fun validBlocklistValue(value: Any?): Boolean {
    val block = value as? JSONObject ?: return false
    if (block.length() == 0) return false
    if (block.keys().asSequence().any { it !in setOf("enabled", "domains") }) return false
    if (block.has("enabled") && block.opt("enabled") !is Boolean) return false
    if (block.has("domains")) {
        val domains = block.opt("domains") as? JSONArray ?: return false
        if ((0 until domains.length()).any { index ->
            val domain = domains.opt(index) as? String ?: return@any true
            !validText(domain, 240)
        }) return false
    }
    return true
}

private fun collectConfigLeaves(node: JSONObject, prefix: List<String>, out: MutableList<Pair<List<String>, Any?>>): Boolean {
    for (key in node.keys()) {
        val path = prefix + key
        val dotted = path.joinToString(".")
        val value = node.opt(key)
        if (dotted in hermesSpecialConfigKeys || dotted in hermesDirectConfigKeys) {
            out += path to value
            continue
        }
        if (isHermesSecretKey(key)) return false
        if (value is JSONObject) {
            if (value.length() == 0 || !collectConfigLeaves(value, path, out)) return false
        } else {
            out += path to value
        }
    }
    return true
}

private fun hermesConfigLeafAllowed(leaves: List<Pair<List<String>, Any?>>): Boolean {
    if (leaves.size == 2) {
        val paired = leaves.associate { it.first.joinToString(".") to it.second }
        if (paired.keys !in hermesModelPairKeys) return false
        return paired.all { (key, value) -> key in hermesDirectConfigKeys && directConfigLeafAllowed(key, value) }
    }
    if (leaves.size != 1) return false
    val (path, value) = leaves.single()
    if (path.size == 3 && path[0] == "tts" && path[1] in hermesTtsProviders) {
        val fields = hermesTtsProviders.getValue(path[1])
        return path[2] in fields && value is String && validText(value)
    }
    val key = path.joinToString(".")
    return key in hermesDirectConfigKeys && directConfigLeafAllowed(key, value)
}

internal fun hermesConfigWriteBodyAllowed(body: JSONObject?): Boolean {
    if (body == null || !body.exactKeys("config", "profile")) return false
    val profile = body.opt("profile") as? String ?: return false
    if (!hermesProfileId.matches(profile)) return false
    val config = body.optJSONObject("config") ?: return false
    if (config.length() == 0) return false
    val leaves = mutableListOf<Pair<List<String>, Any?>>()
    if (!collectConfigLeaves(config, emptyList(), leaves)) return false
    return hermesConfigLeafAllowed(leaves)
}

internal fun hermesProfileRenameBodyAllowed(body: JSONObject?): Boolean {
    if (body == null || !body.exactKeys("new_name")) return false
    val name = body.opt("new_name") as? String ?: return false
    return hermesProfileId.matches(name) && name !in hermesReservedProfileNames
}

internal fun hermesDescribeAutoBodyAllowed(body: JSONObject?): Boolean =
    body != null && body.exactKeys("overwrite") && body.opt("overwrite") is Boolean

internal fun hermesPairingApproveBodyAllowed(body: JSONObject?): Boolean {
    if (body == null || !body.exactKeys("platform", "request_id", "profile")) return false
    val platform = body.opt("platform") as? String ?: return false
    val request = body.opt("request_id") as? String ?: return false
    val profile = body.opt("profile") as? String ?: return false
    return hermesTtsProviderName.matches(platform) && hermesRequestId.matches(request) && hermesProfileId.matches(profile)
}

internal class NativeHermesSettings(
    private val client: BeaconClient,
    private val screens: ScreenCache? = null,
    private val rpc: suspend (String, JSONObject) -> JSONObject = { method, params -> client.nativeRpc(method, params) },
) {
    var refusalPage: (() -> (String, Boolean) -> Boolean)? = null
    private var refusalVisible: (() -> Boolean)? = null
    internal fun refusalStillVisible(): Boolean = refusalVisible?.invoke() != false

    internal fun clearRefusal(key: String) {
        val current = mutable.value
        if (key.isNotBlank() && current.errorKey == key) {
            refusalVisible = null
            mutable.value = current.copy(errorKey = "", errorStatus = null, errorDetail = "")
        }
    }
    private val mutable = MutableStateFlow(NativeHermesSettingsState(profile = client.scope.profile))
    val state: StateFlow<NativeHermesSettingsState> = mutable.asStateFlow()

    private fun cacheRequest(): String = screenRequest(HERMES_SETTINGS_PATH, emptyMap())

    /** [readVersion] is the cache version taken before the GET: a write that landed meanwhile must keep its answer. */
    private fun persistCache(answer: JSONObject, readVersion: ScreenReadVersion?) {
        val cache = screens ?: return
        cache.put(client.scope, HERMES_SETTINGS_CACHE_KEY, cacheRequest(), System.currentTimeMillis(), answer, readVersion)
    }

    suspend fun load(force: Boolean = false): JSONObject? {
        val scope = client.scope
        val profile = scope.profile
        require(hermesProfileId.matches(profile)) { "Invalid Hermes profile" }
        val cache = screens
        if (cache != null) {
            cache.open(scope)
            if (!force) {
                val cached = cache.exact(scope, HERMES_SETTINGS_CACHE_KEY, cacheRequest())?.value
                    ?.let { project(it, profile) }
                if (cached != null) {
                    mutable.value = NativeHermesSettingsState(
                        profile = profile,
                        settings = JSONObject(cached.getJSONObject("settings").toString()),
                        loaded = true,
                        busy = true,
                    )
                }
            }
        }
        mutable.value = mutable.value.copy(busy = true)
        val readVersion = cache?.readVersion(scope, HERMES_SETTINGS_PATH)
        return try {
            val raw = client.nativeGet(HERMES_SETTINGS_PATH)
            val projected = project(raw, profile) ?: throw IllegalStateException("Hermes returned invalid settings")
            // A write invalidates the settings read, so an answer to a read that started before it is the older one.
            // shortcut: that answer is dropped without a fresh read; the card keeps its cached or skeleton state until
            // the page asks again.
            if (readVersion == null || cache == null || cache.readCurrent(scope, HERMES_SETTINGS_PATH, readVersion)) {
                mutable.value = NativeHermesSettingsState(
                    profile = profile,
                    settings = JSONObject(projected.getJSONObject("settings").toString()),
                    loaded = true,
                )
                persistCache(projected, readVersion)
            } else mutable.value = mutable.value.copy(busy = false)
            projected
        } catch (cancelled: CancellationException) {
            mutable.value = mutable.value.copy(busy = false)
            throw cancelled
        } catch (failure: Exception) {
            if (failure is ApiFailure && failure.status == 404) {
                if (cache != null) cache.remove(scope, HERMES_SETTINGS_CACHE_KEY, cacheRequest())
                mutable.value = NativeHermesSettingsState(
                    profile = profile,
                    unavailable = true,
                    errorStatus = 404,
                    errorDetail = if (failure.pluginBehind) PLUGIN_BEHIND_ERROR else failure.message.ifBlank { "Hermes settings are unavailable" },
                )
                null
            } else {
                val current = mutable.value
                mutable.value = current.copy(
                    busy = false,
                    errorStatus = (failure as? ApiFailure)?.status,
                    errorDetail = if (failure is ApiFailure) failure.message.ifBlank { "Couldn't load Hermes settings" } else appErrorText(failure),
                )
                null
            }
        }
    }

    private fun putPath(key: String, value: Any?): JSONObject {
        val parts = key.split(".")
        val root = JSONObject()
        var node = root
        for (index in 0 until parts.lastIndex) {
            val child = JSONObject()
            node.put(parts[index], child)
            node = child
        }
        node.put(parts.last(), value ?: JSONObject.NULL)
        return root
    }

    private fun configRequest(config: JSONObject, profile: String): HermesWrite.Http {
        val body = JSONObject().put("config", config).put("profile", profile)
        require(hermesConfigWriteBodyAllowed(body)) { "Invalid Hermes setting value" }
        return HermesWrite.Http("/api/config", "PUT", body)
    }

    private fun modelSetBody(task: String, provider: String, model: String, profile: String,
                             reasoning: Any? = null, includeReasoning: Boolean = false): JSONObject =
        JSONObject().put("scope", "auxiliary").put("task", task).put("provider", provider)
            .put("model", model).put("profile", profile).apply {
                if (includeReasoning) put("reasoning_effort", reasoning ?: JSONObject.NULL)
            }.also { require(hermesModelSetBodyAllowed(it)) { "Invalid model assignment" } }

    private fun buildModelWrite(task: String, provider: String, model: String, profile: String): HermesWrite {
        require(task in hermesModelTasks) { "Unknown Hermes model task" }
        val isAuxiliary = task in hermesAuxTasks
        if (isAuxiliary) require(hermesProviderId.matches(provider)) { "Invalid provider" }
        else require(provider.isEmpty() || hermesProviderId.matches(provider)) { "Invalid provider" }
        require(model.isEmpty() || validText(model)) { "Invalid model" }
        if (isAuxiliary) return HermesWrite.Http("/api/model/set", "POST", modelSetBody(task, provider, model, profile))
        val config = when (task) {
            "delegation" -> JSONObject().put("delegation", JSONObject().put("provider", provider).put("model", model))
            "cron" -> JSONObject().put("cron", JSONObject().put("model_provider", provider).put("model", model))
            "background_review" -> JSONObject().put("auxiliary", JSONObject().put("background_review",
                JSONObject().put("provider", provider).put("model", model)))
            else -> JSONObject().put("auxiliary", JSONObject().put(task,
                JSONObject().put("provider", provider).put("model", model)))
        }
        return configRequest(config, profile)
    }

    private fun optimisticModelSettings(task: String, provider: String, model: String, previous: JSONObject): JSONObject {
        val next = JSONObject(previous.toString())
        when (task) {
            in hermesAuxTasks -> {
                next.put("auxiliary.$task.provider", provider)
                next.put("auxiliary.$task.model", model)
            }
            "delegation" -> {
                next.put("delegation.provider", provider)
                next.put("delegation.model", model)
            }
            "cron" -> {
                next.put("cron.model_provider", provider)
                next.put("cron.model", model)
            }
            "background_review" -> {
                next.put("auxiliary.background_review.provider", provider)
                next.put("auxiliary.background_review.model", model)
            }
            else -> {
                val block = next.optJSONObject("auxiliary.$task")?.let { JSONObject(it.toString()) } ?: JSONObject()
                next.put("auxiliary.$task", block.put("provider", provider).put("model", model))
            }
        }
        return next
    }

    private fun buildWrite(key: String, value: Any?, current: JSONObject, profile: String): HermesWrite {
        require(key in hermesWritableSettingKeys) { "Unknown Hermes setting" }
        // Older Hermes has no default for this key, so its answer omits it and the app hides the switch.
        require(key != "display.prompt_suggestions" || current.has(key)) { "Unknown Hermes setting" }
        val raw = if (value == null) JSONObject.NULL else value
        if (key in hermesAuxSlotKeys) {
            // The picker assigns auxiliary models; only the effort goes through a single slot key.
            require(key.endsWith(".reasoning_effort")) { "Assign auxiliary models with setModel" }
            val task = key.removeSuffix(".reasoning_effort").removePrefix("auxiliary.")
            val provider = (current.opt("auxiliary.$task.provider") as? String)?.takeIf { it.isNotBlank() } ?: "auto"
            val model = current.opt("auxiliary.$task.model") as? String ?: ""
            if (!acceptedModelEffort(raw)) throw IllegalArgumentException("Invalid reasoning effort")
            return HermesWrite.Http("/api/model/set", "POST",
                modelSetBody(task, provider, model, profile, raw, includeReasoning = true))
        }
        if (key == "model.context_length") {
            val length = raw as? Number ?: throw IllegalArgumentException("Invalid context size")
            return configRequest(JSONObject().put("model_context_length", length), profile)
        }
        if (key == "agent.reasoning_effort") {
            val effort = when {
                raw == JSONObject.NULL -> ""
                raw is String -> raw.trim()
                else -> throw IllegalArgumentException("Invalid reasoning effort")
            }
            if (effort.isNotEmpty() && effort !in HermesReasoningLevels) throw IllegalArgumentException("Invalid reasoning effort")
            return configRequest(putPath(key, effort), profile)
        }
        if (key == "display.personality") {
            val personality = when {
                raw == JSONObject.NULL -> ""
                raw is String -> raw
                else -> throw IllegalArgumentException("Invalid personality")
            }
            if (!validText(personality, 4096)) throw IllegalArgumentException("Invalid personality")
            return HermesWrite.Rpc("config.set", JSONObject().put("key", "personality").put("value", personality))
        }
        if (key == "moa.default_preset") {
            val preset = raw as? String ?: throw IllegalArgumentException("Invalid MoA preset")
            val presets = current.optJSONObject("moa.presets") ?: throw IllegalArgumentException("Unknown MoA preset")
            if (!presets.has(preset)) throw IllegalArgumentException("Unknown MoA preset")
        }
        if (key.startsWith("tts.") && key != "tts.provider") {
            val field = key.removePrefix("tts.")
            val provider = (current.opt("tts.provider") as? String).orEmpty()
            if (field !in hermesTtsValueKeys || field !in hermesTtsProviders[provider].orEmpty()) {
                throw IllegalArgumentException("This voice field is not available for the selected provider")
            }
            if (raw !is String || !validText(raw)) throw IllegalArgumentException("Invalid TTS value")
            val config = JSONObject().put("tts", JSONObject().put(provider, JSONObject().put(field, raw)))
            return configRequest(config, profile)
        }
        return configRequest(putPath(key, raw), profile)
    }

    private fun optimisticSettings(key: String, value: Any?, previous: JSONObject): JSONObject {
        val next = JSONObject(previous.toString())
        if (key == "tts.provider") {
            for (field in hermesTtsValueKeys) next.remove("tts.$field")
            next.put(key, copyJson(value))
        } else if (key == "security.website_blocklist" && value is JSONObject) {
            val block = next.optJSONObject(key) ?: JSONObject()
            value.keys().forEach { block.put(it, copyJson(value.opt(it))) }
            next.put(key, block)
        } else {
            next.put(key, copyJson(value))
        }
        return next
    }

    private fun optimisticallyResetAuxiliary(previous: JSONObject): JSONObject {
        val next = JSONObject(previous.toString())
        for (task in hermesAuxTasks) {
            next.put("auxiliary.$task.provider", "auto")
            next.put("auxiliary.$task.model", "")
            next.put("auxiliary.$task.reasoning_effort", JSONObject.NULL)
        }
        return next
    }

    private suspend fun performWrite(key: String, write: HermesWrite, previous: JSONObject, optimistic: JSONObject, visible: (() -> Boolean)?): Boolean {
        val before = mutable.value
        val scope = client.scope
        mutable.value = before.copy(
            settings = JSONObject(optimistic.toString()),
            busy = true,
            saving = key,
            errorKey = "",
            errorStatus = null,
            errorDetail = "",
        )
        refusalVisible = null
        val post = refusalPage?.invoke()
        val report: (String) -> Boolean = { line ->
            val onSurface = visible?.invoke() != false
            (post?.invoke(line, onSurface) ?: onSurface).also { if (it) refusalVisible = visible }
        }
        // A tapped change and its receipt outlast the page that made it.
        return withContext(NonCancellable) { settleWrite(key, write, before, previous, optimistic, scope, report) }
    }

    private suspend fun settleWrite(
        key: String, write: HermesWrite, before: NativeHermesSettingsState, previous: JSONObject, optimistic: JSONObject,
        scope: dev.hermes.android.core.Scope, reportRefusal: (String) -> Boolean,
    ): Boolean {
        return try {
            when (write) {
                is HermesWrite.Http -> {
                    var result = client.nativeRequest(write.path, write.method, write.body, write.params)
                    if (write.path == "/api/model/set") {
                        if (result.optBoolean("confirm_required")) {
                            val retry = JSONObject(write.body.toString()).put("confirm_expensive_model", true)
                            result = client.nativeRequest(write.path, write.method, retry, write.params)
                        }
                        if (result.optBoolean("confirm_required")) {
                            throw ApiFailure(409, result.string("confirm_message").ifBlank { "Hermes did not confirm that model change." })
                        }
                        if (result.has("ok") && !result.optBoolean("ok")) {
                            throw ApiFailure(409, result.string("detail").ifBlank { "Hermes refused this change." })
                        }
                    }
                }
                is HermesWrite.Rpc -> rpc(write.method, write.params)
            }
            mutable.value = before.copy(
                settings = JSONObject(optimistic.toString()),
                loaded = true,
                busy = false,
                saving = "",
                errorKey = "",
                errorStatus = null,
                errorDetail = "",
            )
            screens?.invalidate(scope, HERMES_SETTINGS_PATH)
            true
        } catch (cancelled: CancellationException) {
            screens?.invalidate(scope, HERMES_SETTINGS_PATH)
            mutable.value = before.copy(settings = JSONObject(previous.toString()), busy = false, saving = "")
            throw cancelled
        } catch (failure: Exception) {
            val status = (failure as? ApiFailure)?.status
            val modelError = key in hermesModelTaskKeys.values || key in hermesAuxSlotKeys || key == "__reset__" || key == HERMES_RESET_UNDO
            val line = if (status == 409 && !modelError) HERMES_SETTING_MANAGED else HERMES_SETTING_SAVE_FAILED
            val inline = reportRefusal(line)
            mutable.value = before.copy(
                settings = JSONObject(previous.toString()), busy = false, saving = "",
                errorKey = if (inline) key else "",
                errorStatus = status.takeIf { inline },
                errorDetail = if (inline) line else "",
            )
            false
        }
    }

    suspend fun set(key: String, value: Any?): Boolean = set(key, value, null)

    suspend fun set(key: String, value: Any?, visible: (() -> Boolean)?, receipt: String = key): Boolean {
        val before = mutable.value
        require(before.loaded && !before.unavailable) { "Load Hermes settings first" }
        val previous = JSONObject(before.settings.toString())
        val write = buildWrite(key, value, previous, client.scope.profile)
        return performWrite(receipt, write, previous, optimisticSettings(key, value, previous), visible)
    }

    suspend fun setModel(task: String, provider: String, model: String): Boolean =
        setModel(task, provider, model, null)

    suspend fun setModel(task: String, provider: String, model: String, visible: (() -> Boolean)?, receipt: String? = null): Boolean {
        val before = mutable.value
        require(before.loaded && !before.unavailable) { "Load Hermes settings first" }
        val previous = JSONObject(before.settings.toString())
        val write = buildModelWrite(task, provider, model, client.scope.profile)
        return performWrite(
            receipt ?: hermesModelTaskKeys.getValue(task),
            write,
            previous,
            optimisticModelSettings(task, provider, model, previous),
            visible,
        )
    }

    suspend fun restoreAuxiliary(previous: JSONObject, onRestored: (String) -> Unit = {}, visible: () -> Boolean): Boolean {
        for (task in hermesAuxTasks) {
            val key = "auxiliary.$task"
            val provider = previous.optString("$key.provider", "auto")
            val model = previous.optString("$key.model")
            val effort = (previous.opt("$key.reasoning_effort") as? String).orEmpty()
            if (provider == "auto" && model.isBlank() && effort.isBlank()) continue
            if (!setModel(task, provider, model, visible, HERMES_RESET_UNDO)) return false
            if (effort.isNotBlank() && !set("$key.reasoning_effort", effort, visible, HERMES_RESET_UNDO)) return false
            onRestored(task)
        }
        for (task in hermesHelpersResetSkips) {
            val (provider, model) = ownHelperModel(previous, task) ?: continue
            if (!setModel(task, provider, model, visible, HERMES_RESET_UNDO)) return false
            onRestored(task)
        }
        return true
    }

    suspend fun resetAuxiliary(): Boolean = resetAuxiliary(null)

    suspend fun resetAuxiliary(visible: (() -> Boolean)?): Boolean {
        val before = mutable.value
        require(before.loaded && !before.unavailable) { "Load Hermes settings first" }
        val previous = JSONObject(before.settings.toString())
        val body = resetBody(client.scope.profile)
        val write = HermesWrite.Http("/api/model/set", "POST", body)
        if (!performWrite("__reset__", write, previous, optimisticallyResetAuxiliary(previous), visible)) return false
        // A refusal here speaks on the same row, and what was reset until then can be undone.
        for (task in hermesHelpersResetSkips) if (ownHelperModel(previous, task) != null &&
            !setModel(task, if (task == "cron") "" else "auto", "", visible, "__reset__")) break
        return true
    }

    companion object {
        fun project(answer: JSONObject, expectedProfile: String? = null): JSONObject? {
            val profile = answer.opt("profile") as? String ?: return null
            if (profile.isBlank() || profile.trim() != profile) return null
            if (expectedProfile != null && profile != expectedProfile) return null
            val settings = answer.optJSONObject("settings") ?: return null
            return JSONObject().put("profile", profile).put("settings", projectHermesSettings(settings))
        }

        fun resetBody(profile: String): JSONObject {
            require(hermesProfileId.matches(profile)) { "Invalid Hermes profile" }
            return JSONObject().put("scope", "auxiliary").put("task", "__reset__")
                .put("provider", "").put("model", "").put("profile", profile)
        }
    }
}
