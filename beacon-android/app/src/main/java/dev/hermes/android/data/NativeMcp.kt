package dev.hermes.android.data

import dev.hermes.android.core.rows
import dev.hermes.android.core.shallowCopy
import dev.hermes.android.core.string
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

private val McpFlowIdPattern = Regex("[A-Za-z0-9_-]{1,160}")
private const val McpPasteShapeError = "Paste a server link or its settings"
private const val McpPasteTokenError = "Add the sign-in token"

internal val SettingsTrustStrings = listOf(
    "Recent",
    "Couldn't start sign-in",
    "Paste a server link or its settings",
    "Add the sign-in token",
    "Removing",
    "Couldn't test",
    "Key works",
    "Key rejected",
    "Couldn't save",
    "Couldn't add server",
    "Couldn't save tool",
    "Couldn't remove server",
    "Removed",
    "Couldn't search skills",
    "Couldn't open skill",
    "Couldn't install skill",
    "Couldn't update skills",
)

internal class NativeMcp(private val client: BeaconClient) {
    private val profile = client.auth.profile

    private fun scoped(): Map<String, String> {
        require(client.auth.profile == profile) { "Profile changed; reopen MCP servers" }
        return mapOf("profile" to profile)
    }

    suspend fun list(): JSONObject = client.nativeGet("/api/mcp/servers", scoped())

    suspend fun add(draft: McpServerDraft): JSONObject =
        client.nativeGet("/api/mcp/servers", scoped(), method = "POST", data = draft.toBody(profile))

    suspend fun remove(name: String): JSONObject =
        client.nativeGet("/api/mcp/servers/${encodeMcpServerName(name)}", scoped(), method = "DELETE")

    suspend fun startOAuth(name: String): JSONObject =
        client.nativeGet("/api/mcp/servers/${encodeMcpServerName(name)}/auth", scoped(), method = "POST", data = JSONObject())

    suspend fun oauthFlow(flowId: String): JSONObject {
        require(McpFlowIdPattern.matches(flowId)) { "Invalid MCP sign-in flow" }
        return client.nativeGet("/api/mcp/oauth/flows/$flowId", scoped())
    }

    suspend fun cancelOAuth(flowId: String): JSONObject {
        require(McpFlowIdPattern.matches(flowId)) { "Invalid MCP sign-in flow" }
        return client.nativeGet("/api/mcp/oauth/flows/$flowId", scoped(), method = "DELETE")
    }

    suspend fun setTools(name: String, include: List<String>?, exclude: List<String>?): JSONObject {
        require(include == null || exclude == null) { "Choose an include or exclude filter" }
        val body = JSONObject().put("profile", profile)
        when {
            include != null -> body.put("include", strings(include))
            exclude != null -> body.put("exclude", strings(exclude))
        }
        return client.nativeGet(
            "/api/mcp/servers/${encodeMcpServerName(name)}/tools",
            scoped(),
            method = "PUT",
            data = body,
        )
    }

    suspend fun setToolEnabled(name: String, tool: String, enabled: Boolean): JSONObject {
        val row = checkNotNull(list().rows("servers").firstOrNull { it.string("name") == name })
        val now = parseMcpToolFilter(row.opt("tools"))
        check(!now.fixed) { "A pattern sets these tools" }
        val filter = toggleMcpTool(now, tool, enabled)
        return setTools(name, filter.include, filter.exclude)
    }
}

internal fun validMcpServerName(value: String): Boolean =
    value.isNotBlank() && value.length <= 128 && value != "." && value != ".." &&
        value.none { it.isISOControl() || it == '/' || it == '\\' }

internal fun encodeMcpServerName(value: String): String {
    require(validMcpServerName(value)) { "Invalid MCP server name" }
    return URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20").replace("*", "%2A")
}

private fun strings(values: List<String>): JSONArray =
    JSONArray().apply { values.forEach { put(it) } }

internal data class McpServerDraft(
    val name: String,
    val url: String? = null,
    val command: String? = null,
    val args: List<String> = emptyList(),
    val env: Map<String, String> = emptyMap(),
    val auth: String = "none",
    val bearerToken: String? = null,
) {
    fun toBody(profile: String): JSONObject {
        val body = JSONObject().put("name", name).put("profile", profile)
        when {
            url != null -> body.put("url", url)
            command != null -> body.put("command", command)
        }
        if (args.isNotEmpty()) body.put("args", strings(args))
        if (env.isNotEmpty()) body.put("env", JSONObject().apply { env.forEach { (key, value) -> put(key, value) } })
        if (auth != "none") body.put("auth", auth)
        bearerToken?.let { body.put("bearer_token", it) }
        return body
    }
}

internal fun parseMcpPaste(text: String): McpServerDraft {
    val pasted = text.trim()
    require(pasted.isNotEmpty()) { McpPasteShapeError }
    if (!pasted.startsWith("{")) return fromUrl(pasted)
    val value = try { JSONObject(pasted) }
        catch (_: JSONException) { throw IllegalArgumentException(McpPasteShapeError) }
    return fromJson(unwrapMcpServer(value))
}

private fun fromUrl(value: String): McpServerDraft {
    require(validHttpUrl(value)) { McpPasteShapeError }
    return McpServerDraft(name = serverNameFromUrl(value), url = value)
}

private fun unwrapMcpServer(value: JSONObject): JSONObject {
    val wrapper = listOf("mcpServers", "mcp_servers").firstOrNull { value.has(it) } ?: return value
    require(value.length() == 1) { McpPasteShapeError }
    val servers = value.optJSONObject(wrapper)
    require(servers != null && servers.length() == 1) { McpPasteShapeError }
    val name = servers.keys().next()
    require(validMcpServerName(name)) { McpPasteShapeError }
    val entry = servers.optJSONObject(name)
    require(entry != null) { McpPasteShapeError }
    return entry.shallowCopy().put("name", name)
}

private fun fromJson(value: JSONObject): McpServerDraft {
    val url = value.optString("url").trim().takeIf(String::isNotEmpty)
    val command = value.optString("command").trim().takeIf(String::isNotEmpty)
    require((url == null) != (command == null)) { McpPasteShapeError }
    require(url == null || validHttpUrl(url)) { McpPasteShapeError }
    val name = value.optString("name").trim().ifBlank { url?.let(::serverNameFromUrl).orEmpty() }
    require(validMcpServerName(name)) { McpPasteShapeError }
    val headers = value.optJSONObject("headers")
    require(!value.has("headers") || value.isNull("headers") || headers != null) { McpPasteShapeError }
    val headerToken = bearerHeaderToken(headers)
    val requestedAuth = value.optString("auth", "none").trim().lowercase().ifBlank { "none" }
    val auth = if (headerToken != null) "header" else requestedAuth
    require(auth in setOf("none", "oauth", "header")) { McpPasteShapeError }
    require(url != null || auth == "none" && headers == null) { McpPasteShapeError }
    val explicitToken = bearerTokenValue(value.optString("bearer_token"))
    val token = headerToken ?: explicitToken
    require(headerToken == null || (requestedAuth == "none" || requestedAuth == "header") &&
        (explicitToken == null || explicitToken == headerToken)) { McpPasteShapeError }
    require(auth != "header" || token != null) { McpPasteTokenError }
    require(token == null || auth == "header") { McpPasteShapeError }
    val args = readStrings(value.optJSONArray("args"))
    val env = readEnvironment(value.optJSONObject("env"))
    require(url == null || args.isEmpty() && env.isEmpty()) { McpPasteShapeError }
    return McpServerDraft(
        name = name,
        url = url,
        command = command,
        args = args,
        env = env,
        auth = auth,
        bearerToken = token,
    )
}

private fun bearerHeaderToken(headers: JSONObject?): String? {
    if (headers == null || headers.length() == 0) return null
    val names = headers.keys()
    var token: String? = null
    while (names.hasNext()) {
        val key = names.next()
        require(key.trim().equals("Authorization", ignoreCase = true) && token == null) { McpPasteShapeError }
        val raw = headers.optString(key).trim()
        val match = Regex("^Bearer\\s+(.+)$", RegexOption.IGNORE_CASE).matchEntire(raw)
            ?: throw IllegalArgumentException(McpPasteTokenError)
        val value = match.groupValues[1].trim()
        require(value.isNotEmpty()) { McpPasteTokenError }
        token = value
    }
    return token
}

private fun bearerTokenValue(raw: String): String? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val bearer = Regex("^Bearer\\s+(.+)$", RegexOption.IGNORE_CASE).matchEntire(trimmed)
    return (bearer?.groupValues?.get(1) ?: trimmed).trim().takeIf(String::isNotEmpty)
}

private fun validHttpUrl(value: String): Boolean = runCatching {
    val uri = URI(value)
    uri.scheme?.lowercase() in setOf("http", "https") && !uri.host.isNullOrBlank()
}.getOrDefault(false)

private fun serverNameFromUrl(value: String): String {
    val uri = runCatching { URI(value) }.getOrNull() ?: return "mcp-server"
    val raw = uri.path.orEmpty().split('/').lastOrNull { it.isNotBlank() }
        ?: uri.host.orEmpty().substringBefore('.')
    val cleaned = raw.lowercase().map { character ->
        if (character.isLetterOrDigit() || character == '-' || character == '_') character else '-'
    }.joinToString("").trim('-').take(64)
    return cleaned.ifBlank { "mcp-server" }
}

private fun readStrings(values: JSONArray?): List<String> {
    if (values == null) return emptyList()
    return (0 until values.length()).mapNotNull { index ->
        values.optString(index).trim().takeIf(String::isNotEmpty)
    }
}

private fun readEnvironment(values: JSONObject?): Map<String, String> {
    if (values == null) return emptyMap()
    val result = LinkedHashMap<String, String>()
    val names = values.keys()
    while (names.hasNext()) {
        val key = names.next().trim()
        val value = values.optString(key)
        if (key.isNotBlank()) result[key] = value
    }
    return result
}

internal data class McpToolFilter(
    val include: List<String>? = null,
    val exclude: List<String>? = null,
) {
    private val patterns by lazy { (include ?: exclude).orEmpty().filter(::isMcpPattern) }
    private val globs by lazy { patterns.mapNotNull(::mcpGlob) }
    /** A pattern is Hermes' to read: the phone shows what it matches and rewrites no such list. */
    val fixed: Boolean get() = patterns.isNotEmpty()
    fun lists(tool: String): Boolean = tool in (include ?: exclude).orEmpty() || globs.any { it.matches(tool) }
}

internal fun isMcpPattern(entry: String): Boolean = entry.any { it in "*?[" }

/** Python's fnmatchcase, which Hermes matches with: `*`, `?`, `[set]`, `[!set]`; an unclosed `[` is itself. */
private fun mcpGlob(pattern: String): Regex? {
    val out = StringBuilder()
    var at = 0
    while (at < pattern.length) {
        val next = pattern[at++]
        // A `]` that opens a set is a member of it.
        val end = if (next == '[') pattern.indexOf(']', at + if (pattern.startsWith("!", at)) 2 else 1) else -1
        when {
            next == '*' -> out.append(".*")
            next == '?' -> out.append('.')
            end >= 0 -> {
                val set = pattern.substring(at, end)
                out.append(if (set.startsWith("!")) "[^" else "[")
                    .append(set.removePrefix("!").replace(Regex("""[\\\[\]\{\}&^]""")) { "\\" + it.value }).append(']')
                at = end + 1
            }
            next.isLetterOrDigit() || next == '_' || next == '-' -> out.append(next)
            else -> out.append('\\').append(next)
        }
    }
    // A backwards range such as `[z-a]` matches nothing.
    return runCatching { Regex(out.toString(), RegexOption.DOT_MATCHES_ALL) }.getOrNull()
}

internal fun parseMcpToolFilter(tools: Any?): McpToolFilter {
    val value = tools as? JSONObject ?: return McpToolFilter()
    // Hermes also takes one name written alone.
    fun names(key: String) = readStrings(value.optJSONArray(key) ?: (value.opt(key) as? String)?.let { JSONArray().put(it) })
    val include = if (value.has("include")) names("include") else null
    val exclude = if (include != null) null else if (value.has("exclude")) names("exclude") else null
    return McpToolFilter(include = include, exclude = exclude)
}

internal fun mcpToolEnabled(filter: McpToolFilter, tool: String): Boolean =
    filter.lists(tool) == (filter.include != null)

internal fun toggleMcpTool(filter: McpToolFilter, tool: String, enabled: Boolean): McpToolFilter {
    if (filter.include != null) {
        val next = filter.include.toMutableList()
        if (enabled) {
            if (tool !in next) next += tool
        } else {
            next.removeAll { it == tool }
        }
        return McpToolFilter(include = next, exclude = null)
    }
    val next = filter.exclude.orEmpty().toMutableList()
    if (enabled) {
        next.removeAll { it == tool }
    } else if (tool !in next) {
        next += tool
    }
    return McpToolFilter(include = null, exclude = next)
}

internal data class McpOAuthFlow(
    val serverName: String,
    val flowId: String,
    val status: String,
    val authorizationUrl: String = "",
    val error: String = "",
) {
    val done: Boolean get() = status in setOf("approved", "error")
}

internal fun parseMcpOAuth(response: JSONObject): McpOAuthFlow = McpOAuthFlow(
    serverName = response.optString("server_name").trim(),
    flowId = response.optString("flow_id").trim(),
    status = response.optString("status").trim(),
    authorizationUrl = response.optString("authorization_url").trim(),
    error = response.optString("error").trim(),
)
