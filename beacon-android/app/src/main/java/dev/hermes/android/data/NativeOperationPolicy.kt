package dev.hermes.android.data

import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI

/** The plugin's owner-only route that turns Beacon on for one profile through Hermes' own activation (hermes-plugin admin_api.py). */
internal const val PROFILE_PLUGIN_ENABLE_PATH = "/api/plugins/beacon/admin/profile-plugin/enable"
/** The plugin lets go of a profile's files, so that Hermes can move its folder; a plugin without the route answers 404. */
internal const val PROFILE_RELEASE_PATH = "/api/plugins/beacon/admin/profile/release"
/** Hermes' activation can take tens of seconds the first time (the PM transaction); the plugin itself gives up after 120 s. */
internal const val PROFILE_TURN_ON_TIMEOUT_MS = 130_000L
internal const val LEARNING_NODE_PATH = "/api/learning/node"
internal const val LEARNING_RESTORE_PATH = "/api/plugins/beacon/mobile/learning/restore"

/**
 * Routes a newer Hermes serves and an older one does not. The app calls one only after Hermes' own answer says it can: the update
 * status carries `can_cancel`, so idea 241's Cancel is offered on a Hermes that has the route and never on one that does not. The
 * contract check reads this list (hermes-plugin/beacon/tests/test_hermes_contract.py), so a present-only route is not a gap the way a
 * guarded import is not.
 */
internal val optionalHermesRoutes = setOf(
    // Idea 241: stopping an update that is waiting for work (hermes_cli/web_routers/actions.py:403 on 2e0157dd).
    "/api/hermes/update/cancel",
)

/** Closed allowlist: an old operation identifier is never itself an HTTP fallback. */
internal object NativeOperationPolicy {
    private val paths = setOf(
        "/", "/api/auth/providers", "/auth/password-login", "/auth/logout", "/auth/native/authorize", "/auth/native/token", "/auth/native/refresh", "/api/auth/me", "/api/auth/ws-ticket", "/api/ws",
        // Lock is Hermes' own route for the flag `hermes curator lock` writes (hermes_cli/web_routers/skills.py:418); Pin has no
        // route upstream and goes through the plugin's own `/mobile/skills/pin`, which writes the same record.
        "/api/skills", "/api/skills/content", "/api/skills/toggle", "/api/skills/lock", "/api/memory",
        // The curator's report and its two controls (hermes_cli/web_routers/status.py:854-894), for idea 377.
        "/api/curator", "/api/curator/paused", "/api/curator/run",
        "/api/hermes/update/check",
        "/api/model/info", "/api/model/options",
        "/api/sessions", "/api/sessions/search",
        "/api/tools/toolsets", "/api/files", "/api/files/download", "/api/files/upload",
        "/api/fs/list", "/api/fs/read-text", "/api/fs/write-text", "/api/fs/download", "/api/cron/jobs", "/api/cron/delivery-targets",
        // Hermes' own automation catalogue, beside its dashboard's read (idea 236): a Hermes without it answers 404 and draws no strip.
        "/api/cron/blueprints"
    )
    // Stop (idea 235) is Hermes' own cancel of a live run; the schedule itself stays untouched.
    private val cronPath = Regex("/api/cron/jobs/[A-Za-z0-9_-]+(?:/(?:pause|resume|trigger|runs|cancel))?")
    private val kanbanPath = Regex("/api/plugins/kanban/(?:board|boards|tasks(?:/[A-Za-z0-9_-]+)?)")
    // Row 242: one Kanban task's log, comments and triage, plus Stop run. Each subpath opens only its own method.
    private val kanbanTaskLogPath = Regex("/api/plugins/kanban/tasks/[A-Za-z0-9_-]{1,160}/log")
    private val kanbanTaskActionPath = Regex("/api/plugins/kanban/tasks/[A-Za-z0-9_-]{1,160}/(?:comments|specify|decompose)")
    private val kanbanRunTerminatePath = Regex("/api/plugins/kanban/runs/[1-9][0-9]{0,18}/terminate")
    private val toolPath = Regex("/api/tools/toolsets/[A-Za-z0-9_.%~-]+")
    // Settings-trust batch 4: provider keys, validation, pooled accounts and OAuth sign-in open only their own method.
    private val oauthProviderSlot = "[a-z0-9][a-z0-9_-]{0,63}"
    private val oauthActionPath = Regex("/api/providers/oauth/$oauthProviderSlot/(?:start|submit)")
    private val oauthPollPath = Regex("/api/providers/oauth/$oauthProviderSlot/poll/[A-Za-z0-9_-]{1,160}")
    private val oauthSubmitPath = Regex("/api/providers/oauth/$oauthProviderSlot/submit")
    private val skillsHubReads = setOf("/api/skills/hub/sources", "/api/skills/hub/search", "/api/skills/hub/updates", "/api/skills/hub/preview", "/api/skills/hub/official")
    // MCP server reads, removal, sign-in and filters; no route accepts another method or arbitrary path segment.
    private const val mcpNameSegment = "(?:[A-Za-z0-9_.~-]|%[A-Fa-f0-9]{2})+"
    private val mcpServerPath = Regex("/api/mcp/servers/$mcpNameSegment")
    private val mcpServerActionPath = Regex("/api/mcp/servers/$mcpNameSegment/(?:test|auth|enabled|tools)")
    private val mcpEnabledPath = Regex("/api/mcp/servers/$mcpNameSegment/enabled")
    private val mcpToolsPath = Regex("/api/mcp/servers/$mcpNameSegment/tools")
    private val mcpOAuthFlowPath = Regex("/api/mcp/oauth/flows/[A-Za-z0-9_-]{1,160}")
    private val envKeyOnly = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")
    private val oauthSessionOnly = Regex("[A-Za-z0-9_-]{1,160}")
    private val mcpCreateKeys = setOf("name", "profile", "url", "command", "args", "env", "auth", "bearer_token")
    // Beacon's own install from the app, and the gateway restart that finishes it: both POST only, both asked of the owner first.
    private const val beaconPluginInstallPath = "/api/dashboard/agent-plugins/install"
    // What Hermes lists for Beacon (installed, on, version on disk): the one read a repair needs before Beacon's own routes answer.
    private const val pluginHubPath = "/api/dashboard/plugins/hub"
    private const val beaconPluginEnablePath = "/api/dashboard/agent-plugins/beacon/enable"
    private const val gatewayRestartPath = "/api/gateway/restart"
    // Hermes' own update: start it (POST), read its action log and the latest receipt (GET). Only the update's own action is open.
    private const val hermesUpdatePath = "/api/hermes/update"
    private const val updateStatusPath = "/api/actions/hermes-update/status"
    private const val updateReceiptPath = "/api/hermes/update/receipt"
    // Settings trust batch 3: reads stay read-only, actions stay POST-only, and only the five action logs this batch starts are open.
    private val settingsTrustGetPaths = setOf(
        "/api/status", "/api/logs", "/api/ops/checkpoints", "/api/analytics/usage", "/api/analytics/models",
        "/api/learning/graph", "/api/ops/backup/download",
    )
    private val settingsTrustPostPaths = setOf(
        "/api/ops/doctor", "/api/ops/security-audit", "/api/ops/checkpoints/prune", "/api/ops/backup",
    )
    private val settingsTrustActionStatusPaths = setOf(
        "/api/actions/doctor/status", "/api/actions/security-audit/status",
        "/api/actions/checkpoints-prune/status", "/api/actions/backup/status",
        "/api/actions/gateway-restart/status",
    )
    private val learningNodeId = Regex("^(?:memory:(?:memory|profile):[0-9]{1,9}(?::[A-Za-z0-9_-]{1,64})?|[a-z0-9][a-z0-9._-]{0,63})$")
    private val learningSkillName = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    // Idea 241: the two answers to a waiting update — stop waiting for the work, or stop the update itself.
    private const val updateCancelPath = "/api/hermes/update/cancel"
    // Hermes' own audio transcription (hermes_cli/web_routers/audio.py): one base64 recording, POST only.
    private const val audioTranscribePath = "/api/audio/transcribe"
    private const val deviceLinkPath = "/api/plugins/beacon/devices/link"
    private const val devicesPath = "/api/plugins/beacon/devices"
    // Hermes' profile id (hermes_constants.PROFILE_ID_RE) as the one field the turn-on route takes.
    private val profileIdOnly = Regex("[a-z0-9][a-z0-9_-]{0,63}")
    private val devicePath = Regex("/api/plugins/beacon/devices/[A-Za-z0-9_-]{1,128}")
    // Hermes' profile id (hermes_constants.PROFILE_ID_RE). Only the routes the app uses for profiles are open (read and write a profile's role text, write its default model), each with its own method.
    private val profilePath = Regex("/api/profiles/[a-z0-9][a-z0-9_-]{0,63}")
    private val profileRolePath = Regex("/api/profiles/[a-z0-9][a-z0-9_-]{0,63}/(?:description|soul|model)")
    private val profileSoulPath = Regex("/api/profiles/[a-z0-9][a-z0-9_-]{0,63}/soul")
    private val profileDescribePath = Regex("/api/profiles/[a-z0-9][a-z0-9_-]{0,63}/describe-auto")
    // Supported upstream history reads only (latest-descendant verifies a compression chain); mutations stay in the native /api/ws RPC surface.
    private val sessionPath = Regex("/api/sessions/[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}(?:/(?:messages(?:/around)?|timeline|latest-descendant|mutation-snapshot))?")
    // Row 185: one full history row, never another session action or a non-numeric path segment.
    private val sessionMessageRowPath = Regex("/api/sessions/[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}/messages/[1-9][0-9]{0,18}")
    // Pin, unpin, archive and hide: Hermes' own PATCH, which reaches a running gateway itself.
    private val sessionFlagsPath = Regex("/api/sessions/(?!search$|owner-backfill$)[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}")
    /**
     * The one body the install route takes from this app: Beacon's fixed source, `force` and `enable` true, and `ref` a full lowercase 40-hex
     * commit. Any other key, value or source is refused here, before a request exists. Other write routes are checked below with their own exact keys.
     */
    fun installBodyAllowed(path: String, body: org.json.JSONObject?): Boolean {
        // The turn-on route takes exactly {profile: <a Hermes profile id>}, plus auto: true when the phone asks by itself; the client further requires it to be the profile the
        // app is signed in to.
        if (path == PROFILE_PLUGIN_ENABLE_PATH) return body != null && (body.length() == 1 || body.length() == 2 && body.opt("auto") == true) &&
            (body.opt("profile") as? String)?.matches(profileIdOnly) == true
        if (path == PROFILE_RELEASE_PATH) return body?.length() == 1 && (body.opt("profile") as? String)?.matches(profileIdOnly) == true
        if (path == "/api/env") return body == null || envWriteBodyAllowed(body)
        if (path == "/api/providers/validate") return validateBodyAllowed(body)
        if (path == "/api/providers/custom-endpoints") return body == null || customEndpointBodyAllowed(body, false)
        if (path == "/api/providers/custom-endpoints/validate") return customEndpointBodyAllowed(body, true)
        if (path.matches(oauthSubmitPath)) return oauthSubmitBodyAllowed(body)
        if (path == "/api/mcp/servers") return body == null || mcpCreateBodyAllowed(body)
        if (path.matches(mcpEnabledPath)) return mcpEnabledBodyAllowed(body)
        if (path.matches(mcpToolsPath)) return mcpToolsBodyAllowed(body)
        if (path == "/api/skills/hub/install") return skillsInstallBodyAllowed(body)
        if (path == "/api/skills/hub/uninstall") return skillsUninstallBodyAllowed(body)
        if (path == "/api/skills/hub/update") return skillsUpdateBodyAllowed(body)
        if (path == "/api/model/set") return hermesModelSetBodyAllowed(body)
        if (path == "/api/config") return body == null || hermesConfigWriteBodyAllowed(body)
        if (path.matches(profilePath)) return body == null || hermesProfileRenameBodyAllowed(body)
        if (path.matches(profileDescribePath)) return hermesDescribeAutoBodyAllowed(body)
        if (path == "/api/pairing/approve") return hermesPairingApproveBodyAllowed(body)
        if (path == "/api/pairing/revoke") return hermesPairingRevokeBodyAllowed(body)
        if (path == "/api/pairing/clear-pending") return body == null || body.length() == 0
        if (path == "/api/sessions/bulk-delete") return bulkDeleteBodyAllowed(body)
        if (path == audioTranscribePath) return audioTranscribeBodyAllowed(body)
        if (path == LEARNING_NODE_PATH) return body == null || learningEditBodyAllowed(body) || learningDeleteBodyAllowed(body)
        if (path == LEARNING_RESTORE_PATH) return learningRestoreBodyAllowed(body)
        if (path != beaconPluginInstallPath) return true
        return body != null && body.length() == 4 && body.opt("identifier") == dev.hermes.android.updates.BEACON_PLUGIN_SOURCE &&
            body.opt("enable") == true && body.opt("force") == true && (body.opt("ref") as? String)?.let(dev.hermes.android.updates.COMMIT_SHA::matches) == true
    }
    private fun JSONObject.exactKeys(vararg keys: String): Boolean =
        length() == keys.size && keys.all { has(it) }

    /** One recording as a base64 data URL: audio (or video/webm) at most 25 MiB of bytes, and no other fields. */
    private fun audioTranscribeBodyAllowed(body: JSONObject?): Boolean {
        if (body == null) return false
        val keys = body.keys().asSequence().toSet()
        if (keys.isEmpty() || keys.any { it != "data_url" && it != "mime_type" }) return false
        val data = body.opt("data_url") as? String ?: return false
        if (data.length !in 32..(36 * 1024 * 1024)) return false
        if (!data.startsWith("data:") || !data.contains(";base64,")) return false
        val header = data.substringAfter("data:").substringBefore(',').substringBefore(';').lowercase()
        fun audioMime(value: String): Boolean = value.startsWith("audio/") || value == "video/webm"
        if (!audioMime(header)) return false
        if (body.has("mime_type")) {
            val mime = body.opt("mime_type") as? String ?: return false
            if (!audioMime(mime.substringBefore(';').trim().lowercase())) return false
        }
        return true
    }

    private fun JSONObject.profileId(): Boolean = (opt("profile") as? String)?.matches(profileIdOnly) == true

    private fun JSONObject.envKey(): Boolean = (opt("key") as? String)?.matches(envKeyOnly) == true

    private fun JSONObject.secretValue(): Boolean = (opt("value") as? String)?.let { it.isNotBlank() && it.length <= 8192 } == true

    private fun envWriteBodyAllowed(body: JSONObject): Boolean =
        body.exactKeys("key", "value", "profile", "provider_setup") && body.envKey() && body.secretValue() &&
            body.profileId() && body.opt("provider_setup") == true

    private fun validateBodyAllowed(body: JSONObject?): Boolean =
        body != null && body.exactKeys("key", "value", "profile") && body.envKey() && body.secretValue() && body.profileId()

    private fun customEndpointBodyAllowed(body: JSONObject?, validate: Boolean): Boolean {
        if (body == null) return false
        val keys = body.keys().asSequence().toSet()
        val required = setOf("name", "base_url", "model")
        val allowed = required + "api_key" + if (validate) emptySet() else setOf("discover_models", "make_default")
        if (!keys.containsAll(required) || !allowed.containsAll(keys)) return false
        val name = body.opt("name") as? String ?: return false
        val url = body.opt("base_url") as? String ?: return false
        val model = body.opt("model") as? String ?: return false
        if (name.isBlank() || name.length > 200 || !validMcpUrl(url) || url.length > 2048 || model.length > 512 || !validate && model.isBlank()) return false
        if (body.has("api_key") && ((body.opt("api_key") as? String)?.length ?: return false) > 8192) return false
        if (!validate && (body.opt("discover_models") != true || body.opt("make_default") != false)) return false
        return true
    }

    private fun oauthSubmitBodyAllowed(body: JSONObject?): Boolean {
        if (body == null || !body.exactKeys("session_id", "code", "profile") || !body.profileId()) return false
        val session = body.opt("session_id") as? String ?: return false
        val code = body.opt("code") as? String ?: return false
        return session.matches(oauthSessionOnly) && code.isNotBlank()
    }

    private fun mcpCreateBodyAllowed(body: JSONObject): Boolean {
        if (!body.has("name") || !body.has("profile") || !body.profileId()) return false
        if (body.keys().asSequence().any { it !in mcpCreateKeys }) return false
        val name = body.opt("name") as? String ?: return false
        if (!validMcpServerName(name)) return false
        if (body.has("url") && body.opt("url") !is String || body.has("command") && body.opt("command") !is String) return false
        val url = body.opt("url") as? String
        val command = body.opt("command") as? String
        if ((url != null) == (command != null)) return false
        if (url != null && !validMcpUrl(url)) return false
        if (command != null && command.isBlank()) return false
        if (body.has("auth") && body.opt("auth") !is String) return false
        val auth = (body.opt("auth") as? String ?: "none").trim().lowercase().ifBlank { "none" }
        if (auth !in setOf("none", "oauth", "header")) return false
        if (body.has("bearer_token") && body.opt("bearer_token") !is String) return false
        val token = body.opt("bearer_token") as? String
        if (token != null && token.isBlank()) return false
        if (command != null && (auth != "none" || token != null)) return false
        if (auth == "header" && token == null) return false
        if (token != null && auth != "header") return false
        if (body.has("args") && !mcpStringList(body.opt("args"))) return false
        if (body.has("env") && !mcpStringMap(body.opt("env"))) return false
        if (url != null && (body.has("args") || body.has("env"))) return false
        return true
    }

    private fun validMcpUrl(value: String): Boolean = runCatching {
        val uri = URI(value)
        uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
    }.getOrDefault(false)

    private fun mcpStringList(value: Any?): Boolean {
        val array = value as? JSONArray ?: return false
        for (index in 0 until array.length()) {
            val item = array.opt(index) as? String ?: return false
            if (item.isBlank()) return false
        }
        return true
    }

    private fun mcpStringMap(value: Any?): Boolean {
        val map = value as? JSONObject ?: return false
        val names = map.keys()
        while (names.hasNext()) {
            val key = names.next()
            if (key.isBlank() || key.length > 128 || key.any { it.isISOControl() }) return false
            if (map.opt(key) !is String) return false
        }
        return true
    }

    private fun mcpEnabledBodyAllowed(body: JSONObject?): Boolean =
        body != null && body.exactKeys("enabled", "profile") && body.profileId() && body.opt("enabled") is Boolean

    private fun mcpToolsBodyAllowed(body: JSONObject?): Boolean {
        if (body == null || !body.profileId()) return false
        val names = body.keys().asSequence().toSet()
        if ("profile" !in names || names.any { it != "profile" && it != "include" && it != "exclude" }) return false
        val include = "include" in names
        val exclude = "exclude" in names
        if (include && exclude) return false
        if (!include && !exclude) return names == setOf("profile")
        return mcpStringList(body.opt(if (include) "include" else "exclude"))
    }

    private fun skillsInstallBodyAllowed(body: JSONObject?): Boolean {
        if (body == null || !body.exactKeys("identifier", "profile") || !body.profileId()) return false
        val identifier = body.opt("identifier") as? String ?: return false
        return identifier.isNotBlank() && identifier.length <= 240
    }

    private fun skillsUninstallBodyAllowed(body: JSONObject?): Boolean {
        if (body == null || !body.exactKeys("name", "profile") || !body.profileId()) return false
        val name = body.opt("name") as? String ?: return false
        return name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}"))
    }

    private fun skillsUpdateBodyAllowed(body: JSONObject?): Boolean =
        body != null && body.exactKeys("profile") && body.profileId()

    /** Row 237: bulk-delete takes exactly {ids: [...], profile?}; ids are session id shapes, at most 500. */
    private fun bulkDeleteBodyAllowed(body: JSONObject?): Boolean {
        if (body == null) return false
        val keys = body.keys().asSequence().toSet()
        if (keys.any { it != "ids" && it != "profile" } || "ids" !in keys) return false
        if ("profile" in keys && !body.profileId()) return false
        val ids = body.optJSONArray("ids") ?: return false
        if (ids.length() !in 1..500) return false
        for (i in 0 until ids.length()) {
            val id = ids.optString(i)
            if (id.isBlank() || !id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}"))) return false
        }
        return true
    }

    private fun learningEditBodyAllowed(body: JSONObject?): Boolean {
        if (body == null || !body.exactKeys("id", "content", "profile") || !body.profileId()) return false
        val id = body.opt("id") as? String ?: return false
        val content = body.opt("content") as? String ?: return false
        return id.matches(learningNodeId) && content.length <= 100_000
    }

    private fun learningDeleteBodyAllowed(body: JSONObject?): Boolean {
        if (body == null || !body.exactKeys("id", "profile") || !body.profileId()) return false
        return (body.opt("id") as? String)?.matches(learningNodeId) == true
    }

    private fun learningRestoreBodyAllowed(body: JSONObject?): Boolean {
        if (body == null || !body.exactKeys("name")) return false
        return (body.opt("name") as? String)?.matches(learningSkillName) == true
    }

    private fun learningNodeQueryAllowed(method: String, body: JSONObject?, query: Map<String, String>): Boolean = when (method) {
        "GET" -> body == null && query.keys == setOf("id", "profile") &&
            query["id"]?.matches(learningNodeId) == true && query["profile"]?.matches(profileIdOnly) == true
        "PUT", "DELETE" -> query.isEmpty() ||
            query.keys == setOf("profile") && query["profile"] == body?.opt("profile")
        else -> false
    }

    /** Method, query and JSON body all match the one route being called; no extra key or subpath reaches transport. */
    fun requestAllowed(path: String, method: String, body: JSONObject?, query: Map<String, String>): Boolean {
        if (path.startsWith(GIT_REVIEW_PREFIX)) return gitReviewRequestAllowed(path, method, body, query)
        if (!direct(path, method) || !installBodyAllowed(path, body)) return false
        if (path == LEARNING_NODE_PATH) return learningNodeQueryAllowed(method, body, query)
        if (path == LEARNING_RESTORE_PATH) return body != null && body.length() == 1 &&
            query.keys == setOf("beacon_profile") && query["beacon_profile"]?.matches(profileIdOnly) == true
        return true
    }

    internal fun mcpServerRequest(path: String): Boolean = path.matches(mcpServerPath) || path.matches(mcpServerActionPath)

    // The /api/plugins/beacon/* namespace is the optional extension's own routes, not upstream API.
    fun direct(path: String, method: String): Boolean {
        if (path.startsWith(GIT_REVIEW_PREFIX)) return gitReviewDirect(path, method)
        if (path == HERMES_SETTINGS_PATH) return method == "GET"
        if (path.startsWith("$HERMES_SETTINGS_PATH/")) return false
        // GET /api/config answers with the whole loaded config unredacted, so the phone only ever writes it.
        if (path == "/api/config") return method == "PUT"
        if (path == "/api/model/set") return method == "POST"
        if (path == "/api/pairing") return method == "GET"
        if (path == "/api/pairing/approve" || path == "/api/pairing/clear-pending" || path == "/api/pairing/revoke") return method == "POST"
        if (path == LEARNING_NODE_PATH) return method in setOf("GET", "PUT", "DELETE")
        if (path.startsWith("$LEARNING_NODE_PATH/")) return false
        if (path == LEARNING_RESTORE_PATH) return method == "POST"
        if (path == "/api/plugins/beacon/mobile/learning" || path.startsWith("/api/plugins/beacon/mobile/learning/")) return false
        if (path in settingsTrustGetPaths || path in settingsTrustActionStatusPaths) return method == "GET"
        if (path in settingsTrustPostPaths) return method == "POST"
        if (path == "/api/files/upload-stream") return method == "POST"
        if (path == "/api/files/stream") return method == "GET" || method == "HEAD"
        if (path == hermesUpdatePath) return method == "POST"
        if (path == updateStatusPath || path == updateReceiptPath) return method == "GET"
        if (path == updateCancelPath) return method == "POST"
        if (path == audioTranscribePath) return method == "POST"
        if (path == pluginHubPath) return method == "GET"
        if (path == beaconPluginInstallPath || path == beaconPluginEnablePath || path == gatewayRestartPath) return method == "POST"
        if (path == deviceLinkPath || path == PROFILE_PLUGIN_ENABLE_PATH || path == PROFILE_RELEASE_PATH) return method == "POST"
        if (path == devicesPath) return method == "GET" || method == "DELETE"
        if (path.startsWith("/api/plugins/beacon/devices/")) return method == "DELETE" && path.matches(devicePath)
        if (path.matches(sessionMessageRowPath)) return method == "GET" && path.substringAfterLast('/').toLongOrNull() != null
        if (path == "/api/profiles") return method == "GET" || method == "POST"
        if (path == "/api/profiles/active") return method == "GET"
        if (path.startsWith("/api/profiles/")) return method == "DELETE" && path != "/api/profiles/default" && path.matches(profilePath) ||
            method == "PATCH" && path != "/api/profiles/default" && path.matches(profilePath) ||
            method == "PUT" && path.matches(profileRolePath) || method == "GET" && path.matches(profileSoulPath) ||
            method == "POST" && path.matches(profileDescribePath)
        if (path == "/api/sessions/bulk-delete") return method == "POST"
        if ((path == "/api/sessions" || path.startsWith("/api/sessions/")) && method != "GET") return method == "PATCH" && path.matches(sessionFlagsPath)
        if (path == "/api/env") return method == "GET" || method == "PUT"
        if (path == "/api/providers/validate") return method == "POST"
        if (path == "/api/providers/custom-endpoints") return method == "GET" || method == "POST"
        if (path == "/api/providers/custom-endpoints/validate") return method == "POST"
        if (path == "/api/providers/oauth") return method == "GET"
        if (path.matches(oauthActionPath)) return method == "POST"
        if (path.matches(oauthPollPath)) return method == "GET"
        if (path == "/api/mcp/servers") return method == "GET" || method == "POST"
        if (path.matches(mcpServerPath)) return method == "DELETE"
        if (path.matches(mcpServerActionPath)) return when (path.substringAfterLast('/')) {
            "test", "auth" -> method == "POST"
            "enabled", "tools" -> method == "PUT"
            else -> false
        }
        if (path.matches(mcpOAuthFlowPath)) return method == "GET" || method == "DELETE"
        if (path in skillsHubReads) return method == "GET"
        if (path.matches(skillHubActionStatusPath)) return method == "GET"
        if (path == "/api/skills/hub/install" || path == "/api/skills/hub/uninstall" || path == "/api/skills/hub/update") return method == "POST"
        if (path.matches(kanbanTaskLogPath)) return method == "GET"
        if (path.matches(kanbanTaskActionPath)) return method == "POST"
        if (path.matches(kanbanRunTerminatePath)) return method == "POST"
        return path.startsWith("/api/plugins/beacon/") || path in paths || path.matches(cronPath) || path.matches(kanbanPath) || path.matches(toolPath) || path.matches(sessionPath)
    }
}

/**
 * The catalog entries that are the owner's own, as name to description: Hermes lists quick commands under "User commands", plugin commands
 * under "Plugin commands" and skills in `skills` (tui_gateway/command_discovery.py). The phone never hides these, whatever their name.
 */
internal fun ownCommandEntries(catalog: JSONObject): Set<Pair<String, String>> {
    val own = mutableSetOf<Pair<String, String>>()
    val categories = catalog.optJSONArray("categories")
    for (i in 0 until (categories?.length() ?: 0)) {
        val category = categories?.optJSONObject(i) ?: continue
        if (category.string("name") !in setOf("User commands", "Plugin commands")) continue
        val pairs = category.optJSONArray("pairs") ?: continue
        for (j in 0 until pairs.length()) pairs.optJSONArray(j)?.let { own += it.optString(0) to it.optString(1) }
    }
    val skills = catalog.optJSONObject("skills")?.keys()?.asSequence()?.toSet().orEmpty()
    val pairs = catalog.optJSONArray("pairs")
    for (i in 0 until (pairs?.length() ?: 0)) pairs?.optJSONArray(i)?.let { if (it.optString(0) in skills) own += it.optString(0) to it.optString(1) }
    return own
}

internal fun nativeCatalogCommands(catalog: JSONObject, shared: Boolean): JSONArray {
    fun key(name: String) = name.removePrefix("/").lowercase()
    val pairs = catalog.optJSONArray("pairs") ?: JSONArray()
    val own = ownCommandEntries(catalog)
    val skills = catalog.optJSONObject("skills")?.keys()?.asSequence()?.map(::key)?.toSet().orEmpty()
    val metadata = catalog.optJSONObject("commands")
    val rows = linkedMapOf<String, JSONObject>()
    for (i in 0 until pairs.length()) {
        val pair = pairs.optJSONArray(i) ?: continue
        val typed = pair.optString(0)
        val name = key(typed)
        val description = pair.optString(1)
        rows[name] = json("name" to name, "description" to description).apply {
            if (name in skills) put("skill", true)
            if (typed to description in own) put("own", true)
            else if (shared && name !in chatCommandSettings && name !in setOf("model", "queue", "undo"))
                (metadata?.optJSONObject("/$name")?.opt("slash_exec") as? Boolean)?.let { put("runs", it) }
        }
    }
    catalog.optJSONObject("canon")?.let { aliases ->
        for (typed in aliases.keys()) {
            val name = key(typed)
            val canonical = key(aliases.optString(typed))
            if (name !in rows) rows[canonical]?.let { rows[name] = it.copy().put("name", name).put("canonical", canonical) }
        }
    }
    catalog.optJSONObject("retired")?.let { retired ->
        for (typed in retired.keys()) {
            val name = key(typed)
            rows[name] = json("name" to name, "description" to retired.optString(typed), "own" to true)
        }
    }
    return JSONArray(rows.values)
}

/** Chat commands must not route profile configuration writes through command.dispatch. */
internal fun chatModelChoice(argument: String): Pair<String, String> {
    val parts = argument.trim().split(Regex("\\s+"))
    require(parts.size == 1 || parts.size == 3 && parts[1] == "--provider" && parts[2].matches(Regex("[A-Za-z0-9_.:-]+"))) { "Choose the model and provider in the chat's model picker." }
    require(parts[0].isNotBlank() && !parts[0].startsWith("-")) { "Choose a model in this chat." }
    return parts[0] to parts.getOrElse(2) { "" }
}

internal fun chatCommandChangesProfile(name: String, argument: String): Boolean =
    name.lowercase() in setOf("approvals", "approval", "config", "tools", "toolsets", "personality", "codex-runtime", "codex_runtime", "statusbar", "sb", "battery", "timestamps", "ts", "verbose", "focus", "footer", "skin", "indicator", "voice", "wake", "busy", "autoprune", "import") ||
        name.lowercase() in setOf("model", "reasoning", "fast", "yolo") && argument.split(Regex("\\s+")).any { it.lowercase() in setOf("--global", "--persist") || it.startsWith("--global=", true) } ||
        name.lowercase() in setOf("memory", "skills") && argument.substringBefore(' ').lowercase() in setOf("approval", "mode") ||
        name.lowercase() in setOf("snapshot", "snap") && argument.substringBefore(' ').equals("restore", true)

internal fun conversationActionFailure(path: String, error: Throwable, pinned: Boolean? = null): Throwable {
    if (error is NativeAuthExpiredException || error is java.io.IOException && error !is ApiFailure) return error
    if (path == "/api/session/pin") {
        // Hermes' own refusal is the useful line here: not_found, permission_denied,
        // profile_mismatch and the revision/session conflicts already have plain wording.
        if (error is ApiFailure) return ApiFailure(error.status, pinFailureText(error), error.plugin)
        return IllegalStateException("Couldn't ${if (pinned == false) "unpin" else "pin"} this chat. Refresh and try again.")
    }
    // A refused delete says so; a line of its own (busy, sign in again, a reply still running) stays.
    if (path == "/api/session/delete" || path == "/api/sessions/bulk-delete") return when {
        appErrorText(error) != APP_OPERATION_ERROR -> error
        error is ApiFailure -> ApiFailure(error.status, DELETE_REFUSED_ERROR, error.plugin)
        else -> IllegalStateException(DELETE_REFUSED_ERROR)
    }
    val verb = when (path) {
        "/api/session/pin" -> "pin"
        "/api/session/archive" -> "archive or restore"
        "/api/session/rename" -> "rename"
        "/api/session/unread" -> "update the read state of"
        "/api/session/branch" -> "branch"
        "/api/session/update", "/api/models" -> "load or change the model for"
        "/api/reasoning", "/api/mobile/beacon/reasoning" -> "load or change reasoning for"
        "/api/approval/mode", "/api/profile/approval-mode" -> "check or change approvals for"
        "/api/profile/defaults" -> "load the defaults for"
        "/api/tools/toolsets" -> "load toolsets for"
        else -> return error
    }
    val message = if (error is ApiFailure && error.status == 401 && !error.plugin) "Reconnect before changing this chat."
        else "Couldn't $verb this chat. Refresh and try again."
    return if (error is ApiFailure) ApiFailure(error.status, message, error.plugin) else IllegalStateException(message)
}

internal const val PROFILE_DEFAULTS_PATH = "/api/profile/defaults"
/**
 * The plugin's owner-only fallback for a session the canonical authority keeps as read-only history.
 * Canonical is always tried first, so an adopted row (even a keyed one) keeps its own session.updated
 * and this route is reached only after a real not_found refusal; the route refuses an adopted row itself.
 */
internal const val LEGACY_SESSION_PIN_PATH = "/api/plugins/beacon/mobile/session/pin"

internal fun sameApprovalForChange(shown: JSONObject?, live: JSONObject, turnOn: Boolean): Boolean =
    shown != null && live.string("profile_mode") in setOf("manual", "smart") &&
        listOf("scope_key", "session_id", "profile_mode").all { live.string(it).isNotBlank() && shown.string(it) == live.string(it) } &&
        (!turnOn || listOf("session_status_known", "session_bypass").all { shown.opt(it) == live.opt(it) })
/** How long a busy Hermes gets before the chat's defaults are asked for once more. */
internal const val PROFILE_DEFAULTS_RETRY_MS = 2_000L

/**
 * Reads the chat's defaults, and once more after [pauseMs] when the first read fails. Every failed attempt goes to [failed] (1 or 2),
 * so a retry that works leaves no trace on screen. An ended sign-in is not a busy Hermes and is never retried.
 */
internal suspend fun readDefaultsAgain(pauseMs: Long = PROFILE_DEFAULTS_RETRY_MS, failed: (Int, Throwable) -> Unit = { _, _ -> }, read: suspend () -> JSONObject): JSONObject {
    try { return read() }
    catch (first: Throwable) {
        if (first is CancellationException || first is NativeAuthExpiredException || first is ApiFailure && first.status in setOf(401, 403)) throw first
        failed(1, first)
    }
    delay(pauseMs)
    try { return read() }
    catch (second: Throwable) { if (second !is CancellationException) failed(2, second); throw second }
}

/**
 * What the chat shows for its defaults once both reads failed: the last good answer for this account and profile when there is one
 * (the defaults belong to the profile, not to a chat), otherwise a short line for the model picker. Never an app-wide error.
 */
internal fun profileDefaultsAfterFailure(previous: JSONObject?, scopeKey: String, profile: String, session: String, error: Throwable? = null): JSONObject {
    val usable = previous != null && !previous.has("_error") && previous.string("scope_key") == scopeKey && previous.string("profile") == profile &&
        previous.opt("model") is String && previous.string("model").isNotBlank() && previous.opt("reasoning_effort") is String && previous.string("reasoning_effort").isNotBlank()
    return if (usable) previous!!.let { JSONObject(it.toString()) }.put("session_id", session).put("_stale", true)
    else JSONObject().put("_error", if (error != null && beaconOffForProfile(error)) beaconOffLine(error) else "Couldn't load models").put("profile", profile).put("scope_key", scopeKey).put("session_id", session)
}

/**
 * 460: the key a Tools, MCP or usage page keeps its answer under, for [profile]. The signed-in profile keeps the plain key the warm-up
 * and the Settings list read; any other profile carries its own, so one profile's switches, servers and week never reach another's page.
 */
internal fun settingsProfileKey(base: String, profile: String, signedIn: String): String =
    if (profile.isBlank() || profile == signedIn) base else "$base:$profile"

/** 460: the same rule for one MCP server's test answer: the same server name in two profiles keeps two answers. */
internal fun mcpTestKey(name: String, profile: String, signedIn: String): String =
    settingsProfileKey("mcp-test", profile, signedIn) + ":$name"

/** A failed read puts the app-wide error on screen only for a read the owner asked for and not for the chat defaults, which fall back to what was last good. */
internal fun loadFailureRaisesBanner(path: String, force: Boolean, quiet: Boolean, cacheable: Boolean = false): Boolean =
    path != PROFILE_DEFAULTS_PATH && (force || !cacheable) && !quiet
