package dev.hermes.android.data

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.IOException

private val ProviderIdPattern = Regex("[a-z0-9][a-z0-9_-]{0,63}")
private val OAuthSessionPattern = Regex("[A-Za-z0-9_-]{1,160}")
private val EnvKeyPattern = Regex("[A-Za-z_][A-Za-z0-9_]{0,127}")

internal class NativeProviders(private val client: BeaconClient) {
    private val profile = client.auth.profile

    private fun scoped(): Map<String, String> {
        require(client.auth.profile == profile) { "Profile changed; reopen Providers and models" }
        return mapOf("profile" to profile)
    }

    suspend fun modelOptions(includeUnconfigured: Boolean, refresh: Boolean = false): JSONObject {
        val query = scoped() + mapOf("include_unconfigured" to includeUnconfigured.toString(), "refresh" to refresh.toString())
        return if (refresh) client.nativeGetForProfile("/api/model/options", profile, listOf(profile), query,
            timeoutMillis = 120_000, readTimeoutMillis = 120_000)
        else client.nativeGet("/api/model/options", query)
    }

    suspend fun customEndpoints(): JSONObject = client.nativeGet("/api/providers/custom-endpoints", scoped())

    suspend fun validateCustomEndpoint(name: String, url: String, key: String): JSONObject {
        scoped()
        return client.nativeGet("/api/providers/custom-endpoints/validate", method = "POST", data = customEndpoint(name, url, "", key))
    }

    suspend fun saveCustomEndpoint(name: String, url: String, model: String, key: String): JSONObject =
        client.nativeGet("/api/providers/custom-endpoints", scoped(), method = "POST", data = customEndpoint(name, url, model, key)
            .put("discover_models", true).put("make_default", false))

    /** Hermes reads an empty key as "remove the saved one", so a key left blank is not sent. */
    private fun customEndpoint(name: String, url: String, model: String, key: String): JSONObject = JSONObject()
        .put("name", name).put("base_url", url).put("model", model).apply { if (key.isNotBlank()) put("api_key", key) }

    suspend fun saveApiKey(envVar: String, value: String): JSONObject {
        scoped()
        requireEnvKey(envVar)
        requireSecret(value)
        return client.nativeGet(
            "/api/env",
            scoped(),
            method = "PUT",
            data = JSONObject()
                .put("key", envVar)
                .put("value", value)
                .put("profile", profile)
                .put("provider_setup", true),
        )
    }

    suspend fun validateApiKey(envVar: String, value: String): JSONObject {
        scoped()
        requireEnvKey(envVar)
        requireSecret(value)
        return client.nativeGet(
            "/api/providers/validate",
            scoped(),
            method = "POST",
            data = JSONObject()
                .put("key", envVar)
                .put("value", value)
                .put("profile", profile),
        )
    }

    suspend fun startOAuth(providerId: String): JSONObject {
        scoped()
        requireProviderId(providerId)
        return client.nativeGet("/api/providers/oauth/$providerId/start", scoped(), method = "POST", data = JSONObject())
    }

    suspend fun submitOAuth(providerId: String, sessionId: String, code: String): JSONObject {
        scoped()
        requireProviderId(providerId)
        requireSession(sessionId)
        require(code.isNotBlank()) { "Enter the sign-in code" }
        return client.nativeGet(
            "/api/providers/oauth/$providerId/submit",
            scoped(),
            method = "POST",
            data = JSONObject()
                .put("session_id", sessionId)
                .put("code", code.trim())
                .put("profile", profile),
        )
    }

    suspend fun pollOAuth(providerId: String, sessionId: String): JSONObject {
        scoped()
        requireProviderId(providerId)
        requireSession(sessionId)
        return client.nativeGet("/api/providers/oauth/$providerId/poll/$sessionId", scoped())
    }

    private fun requireEnvKey(value: String) {
        require(EnvKeyPattern.matches(value)) { "Invalid credential name" }
    }

    private fun requireProviderId(value: String) {
        require(ProviderIdPattern.matches(value)) { "Invalid provider" }
    }

    private fun requireSession(value: String) {
        require(OAuthSessionPattern.matches(value)) { "Invalid sign-in session" }
    }

    private fun requireSecret(value: String) {
        require(value.isNotBlank() && value.length <= 8192) { "Enter an API key" }
    }
}

/**
 * The variable a new key for [slug] belongs in, blank when it has no saved key. Hermes names it only in its own list of variables
 * once the provider is set up. A provider can also borrow another provider's key: Hermes marks its own variable, which may still be
 * empty, and the key goes there, never over the borrowed one.
 */
internal fun providerSavedKey(env: JSONObject?, slug: String): String = env?.keys()?.asSequence().orEmpty().mapNotNull { name ->
    env?.optJSONObject(name)?.takeIf { it.optBoolean("is_password") && !it.optBoolean("channel_managed") }?.let { row ->
        (row.rows("provider_profiles") + row).firstOrNull { it.string("provider").equals(slug, true) }
            ?.let { Triple(name, row.optBoolean("is_set"), it.optBoolean("primary") || it.optBoolean("provider_primary")) }
    }
}.toList().takeIf { rows -> rows.any { it.second } }?.let { rows -> rows.firstOrNull { it.third } ?: rows.first { it.second } }?.first.orEmpty()

/** [slug]'s row in Hermes' provider list. Endpoints on one address and key share a row under the first one's name. */
internal fun providerRow(providers: List<JSONObject>, slug: String): JSONObject? = providers.firstOrNull { it.string("slug").equals(slug, true) }
    ?: providers.firstOrNull { row -> row.optJSONArray("aliases")?.strings().orEmpty().any { it.equals(slug, true) } }

/** A provider set-up under way: the page's step, the provider it is for, a browser sign-in still waiting and what was typed so far. */
internal data class ProviderSetup(
    val step: String = "", val slug: String = "", val flow: OAuthFlowState? = null,
    val key: String = "", val name: String = "", val url: String = "", val model: String = "", val found: List<String> = emptyList(), val code: String = "",
)

internal data class OAuthProviderRow(
    val id: String,
    val name: String,
    val flow: String,
    val connected: Boolean,
)

internal fun oauthProviderRows(response: JSONObject?): List<OAuthProviderRow> {
    val providers = response?.optJSONArray("providers") ?: return emptyList()
    val rows = ArrayList<OAuthProviderRow>()
    for (index in 0 until providers.length()) {
        val row = providers.optJSONObject(index) ?: continue
        val id = row.optString("id").trim()
        if (id.isBlank()) continue
        rows += OAuthProviderRow(
            id = id,
            name = row.optString("name").trim().ifBlank { id },
            flow = row.optString("flow").trim(),
            connected = row.optJSONObject("status")?.optBoolean("logged_in") == true,
        )
    }
    return rows
}

internal fun canStartOAuth(row: OAuthProviderRow): Boolean = row.flow in setOf("pkce", "device_code")

internal enum class OAuthFlowStatus { Pending, Approved, Failed, Cancelled }

internal data class OAuthFlowState(
    val providerId: String,
    val sessionId: String,
    val flow: String,
    val authUrl: String,
    val userCode: String,
    val pollInterval: Int,
    val status: OAuthFlowStatus = OAuthFlowStatus.Pending,
    val error: String = "",
)

internal fun oauthFlowFromStart(providerId: String, response: JSONObject): OAuthFlowState = OAuthFlowState(
    providerId = providerId,
    sessionId = response.optString("session_id").trim(),
    flow = response.optString("flow").trim(),
    authUrl = response.optString("auth_url").trim().ifBlank { response.optString("verification_url").trim() },
    userCode = response.optString("user_code").trim(),
    pollInterval = response.optInt("poll_interval", 2).coerceIn(1, 30),
)

internal fun polledOAuthFlow(started: OAuthFlowState, response: JSONObject): OAuthFlowState = started.copy(
    status = when (response.optString("status").trim().lowercase()) {
        "approved", "complete", "completed", "success" -> OAuthFlowStatus.Approved
        "cancelled", "canceled", "denied", "expired" -> OAuthFlowStatus.Cancelled
        "error", "failed" -> OAuthFlowStatus.Failed
        else -> OAuthFlowStatus.Pending
    },
    error = response.optString("error_message").ifBlank { response.optString("error") }.trim(),
)

internal suspend fun awaitProviderOAuth(
    flow: OAuthFlowState,
    poll: suspend () -> JSONObject,
): OAuthFlowState {
    var failures = 0
    while (true) {
        delay(flow.pollInterval * 1_000L)
        val answer = try { poll() } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                val transient = if (error is ApiFailure) error.status in 500..599 || error.status in setOf(408, 429)
                    else error is IOException
                if (!transient || ++failures >= 3) throw error
                continue
            }
        failures = 0
        val latest = polledOAuthFlow(flow, answer)
        if (latest.status != OAuthFlowStatus.Pending) return latest
    }
}
