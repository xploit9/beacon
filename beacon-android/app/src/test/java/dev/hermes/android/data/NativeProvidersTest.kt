package dev.hermes.android.data

import dev.hermes.android.core.json
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.io.IOException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class NativeProvidersTest {
    @Test fun customEndpointRequestsAreNarrowAndNeverCached() {
        val path = "/api/providers/custom-endpoints"
        val body = json("name" to "Example", "base_url" to "https://example.invalid/v1", "model" to "model-one", "api_key" to "secret", "discover_models" to true, "make_default" to false)
        assertTrue(NativeOperationPolicy.direct(path, "GET"))
        assertTrue(NativeOperationPolicy.direct(path, "POST"))
        assertFalse(NativeOperationPolicy.direct(path, "DELETE"))
        assertTrue(NativeOperationPolicy.installBodyAllowed(path, body))
        assertFalse(NativeOperationPolicy.installBodyAllowed(path, JSONObject(body.toString()).put("make_default", true)))
        assertFalse(NativeOperationPolicy.installBodyAllowed(path, JSONObject(body.toString()).put("base_url", "file:///tmp/key")))
        val validation = json("name" to "Example", "base_url" to "https://example.invalid/v1", "model" to "", "api_key" to "secret")
        assertTrue(NativeOperationPolicy.installBodyAllowed("$path/validate", validation))
        assertFalse(screenReadCacheable(path, mapOf("profile" to "work"), "work"))
        assertEquals("$path/:endpoint", AppLog.path("$path/private-name"))
    }

    @Test fun providerInventoryAndCustomWritesStayScoped() = runBlocking {
        val fixture = Fixture { json("ok" to true) }
        val client = fixture.client()
        try {
            val providers = NativeProviders(client)
            providers.modelOptions(true)
            providers.customEndpoints()
            providers.validateCustomEndpoint("Synthetic", "https://example.invalid/v1", "fixture-key")
            providers.saveCustomEndpoint("Synthetic", "https://example.invalid/v1", "fixture-model", "fixture-key")
            assertEquals("true", fixture.seen[0].query["include_unconfigured"])
            assertEquals("work", fixture.seen[0].query["profile"])
            assertEquals("work", fixture.seen[1].query["profile"])
            assertEquals("POST", fixture.seen[2].method)
            assertEquals("work", fixture.seen[3].query["profile"])
            assertEquals(false, fixture.seen[3].body?.optBoolean("make_default"))
            assertEquals("fixture-key", fixture.seen[3].body?.optString("api_key"))
            // Hermes removes the saved key when an empty one arrives, so an address changed without typing the key again sends none.
            providers.validateCustomEndpoint("Synthetic", "https://example.invalid/v2", "")
            providers.saveCustomEndpoint("Synthetic", "https://example.invalid/v2", "fixture-model", " ")
            for (sent in fixture.seen.takeLast(2)) assertFalse(sent.path, requireNotNull(sent.body).has("api_key"))
        } finally { client.closeNative() }
    }

    private data class Seen(val method: String, val path: String, val query: Map<String, String>, val body: JSONObject?)

    private class Fixture(private val answer: (Seen) -> JSONObject) {
        val seen = CopyOnWriteArrayList<Seen>()

        fun client(): BeaconClient = BeaconClient(
            AuthContext(
                "https://provider-fixture.example",
                emptyList(),
                owner = "owner",
                profile = "work",
                nativeProvider = "basic",
            ),
            null,
        ) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val body = request.body?.let { written ->
                    val buffer = Buffer()
                    written.writeTo(buffer)
                    if (buffer.size == 0L) null else JSONObject(buffer.readUtf8())
                }
                val found = Seen(
                    request.method,
                    request.url.encodedPath,
                    request.url.queryParameterNames.associateWith { request.url.queryParameter(it).orEmpty() },
                    body,
                )
                seen += found
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(answer(found).toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
    }

    private fun envResponse(): JSONObject = json(
        "OPENAI_API_KEY" to json(
            "is_set" to true,
            "redacted_value" to "fixture-redacted-suffix",
            "category" to "provider",
            "provider" to "openai",
            "provider_label" to "OpenAI",
            "is_password" to true,
            "channel_managed" to false,
        ),
        "DISPLAY_ONLY" to json(
            "is_set" to true,
            "category" to "provider",
            "provider" to "custom",
            "provider_label" to "Custom",
            "is_password" to false,
        ),
    )

    private fun oauthStartJson(): JSONObject = json(
        "session_id" to "session-1",
        "flow" to "pkce",
        "auth_url" to "https://authsvc.example.invalid/start",
        "expires_in" to 600,
        "poll_interval" to 2,
    )

    @Test fun keyWriteAndValidationUseNarrowRoutesAndBodies() = runBlocking<Unit> {
        val fixture = Fixture { seen ->
            when (seen.path) {
                "/api/env" -> json("ok" to true)
                "/api/providers/validate" -> json("ok" to true, "reachable" to true, "message" to "")
                else -> error("Unexpected path " + seen.path)
            }
        }
        val client = fixture.client()
        try {
            NativeProviders(client).saveApiKey("OPENAI_API_KEY", "fixture-value")
            NativeProviders(client).validateApiKey("OPENAI_API_KEY", "fixture-value")
        } finally {
            client.closeNative()
        }

        assertEquals(listOf("PUT /api/env", "POST /api/providers/validate"), fixture.seen.map { it.method + " " + it.path })
        assertTrue(fixture.seen.all { it.query["profile"] == "work" })
        val save = fixture.seen[0].body
        assertEquals("OPENAI_API_KEY", save?.getString("key"))
        assertEquals("fixture-value", save?.getString("value"))
        assertEquals("work", save?.getString("profile"))
        assertEquals(true, save?.optBoolean("provider_setup"))
        assertEquals(setOf("key", "value", "profile", "provider_setup"), save?.keys()?.asSequence()?.toSet())
        val validate = fixture.seen[1].body
        assertEquals("OPENAI_API_KEY", validate?.getString("key"))
        assertEquals("fixture-value", validate?.getString("value"))
        assertEquals("work", validate?.getString("profile"))
        assertEquals(setOf("key", "value", "profile"), validate?.keys()?.asSequence()?.toSet())
    }

    @Test fun providerReadsUseScopedReadRoutes() = runBlocking<Unit> {
        val fixture = Fixture { seen ->
            when (seen.path) {
                "/api/env" -> envResponse()
                "/api/model/info" -> json("provider" to "openai", "model" to "fixture-model")
                "/api/model/options" -> json("providers" to JSONArray().put(json("slug" to "openai", "name" to "OpenAI", "models" to JSONArray().put("fixture-model"))))
                else -> error("Unexpected path " + seen.path)
            }
        }
        val client = fixture.client()
        try {
            assertTrue(client.get("/api/env").has("OPENAI_API_KEY"))
            assertEquals("fixture-model", client.get("/api/model/info").getString("model"))
            val group = client.get("/api/models").getJSONArray("groups").getJSONObject(0)
            assertEquals("fixture-model", group.getJSONArray("models").getJSONObject(0).getString("id"))
        } finally {
            client.closeNative()
        }
        assertEquals(
            listOf("GET /api/env", "GET /api/model/info", "GET /api/model/options"),
            fixture.seen.map { it.method + " " + it.path },
        )
        assertTrue(fixture.seen.all { it.query["profile"] == "work" })
        assertTrue(fixture.seen.all { it.body == null })
    }

    @Test fun oauthClientUsesStartSubmitAndPollRoutes() = runBlocking<Unit> {
        val fixture = Fixture { seen ->
            when (seen.path) {
                "/api/providers/oauth" -> json("providers" to JSONArray())
                "/api/providers/oauth/openai-codex/start" -> oauthStartJson()
                "/api/providers/oauth/openai-codex/submit" -> json("ok" to true, "status" to "approved")
                "/api/providers/oauth/openai-codex/poll/session-1" -> json("status" to "approved")
                else -> error("Unexpected path " + seen.path)
            }
        }
        val client = fixture.client()
        val providers = NativeProviders(client)
        try {
            client.get("/api/providers/oauth")
            providers.startOAuth("openai-codex")
            providers.submitOAuth("openai-codex", "session-1", "fixture-code")
            providers.pollOAuth("openai-codex", "session-1")
        } finally {
            client.closeNative()
        }

        assertEquals(
            listOf(
                "GET /api/providers/oauth",
                "POST /api/providers/oauth/openai-codex/start",
                "POST /api/providers/oauth/openai-codex/submit",
                "GET /api/providers/oauth/openai-codex/poll/session-1",
            ),
            fixture.seen.map { it.method + " " + it.path },
        )
        assertTrue(fixture.seen.all { it.query["profile"] == "work" })
        assertEquals(0, fixture.seen[1].body?.length())
        val submit = fixture.seen[2].body
        assertEquals("session-1", submit?.getString("session_id"))
        assertEquals("fixture-code", submit?.getString("code"))
        assertEquals("work", submit?.getString("profile"))
        assertEquals(setOf("session_id", "code", "profile"), submit?.keys()?.asSequence()?.toSet())
    }

    /** The shape Hermes sends for a provider that is set up: `/api/model/options` no longer names its variable, only `/api/env` does. */
    @Test fun theSavedKeyIsFoundInHermesOwnListOfVariables() {
        fun row(provider: String, set: Boolean, vararg others: String) = json("is_set" to set, "is_password" to true, "category" to "provider", "provider" to provider,
            "provider_profiles" to JSONArray((listOf(provider) + others).map { json("provider" to it) }))
        val env = json("OTHER_API_KEY" to row("shared", false, "shared-cn"), "SHARED_API_KEY" to row("shared", true, "shared-cn"),
            "SHARED_BASE_URL" to row("shared", true).put("is_password", false), "TOKEN" to row("chat", true).put("channel_managed", true))
        assertEquals("SHARED_API_KEY", providerSavedKey(env, "shared"))
        assertEquals("a second provider on the same key", "SHARED_API_KEY", providerSavedKey(env, "shared-cn"))
        assertEquals("", providerSavedKey(env, "chat"))
        assertEquals("", providerSavedKey(env, "signed-in-only"))
        assertEquals("", providerSavedKey(null, "shared"))
    }

    /** Coding Plan also reads Qwen Cloud's key: replacing its own must not write over that one. */
    @Test fun aProvidersOwnKeyIsReplacedNotTheOneItOnlyBorrows() {
        fun row(primary: Boolean, vararg profiles: Pair<String, Boolean>) = json("is_set" to true, "is_password" to true, "provider" to profiles.first().first, "provider_primary" to primary,
            "provider_profiles" to JSONArray(profiles.map { (name, first) -> json("provider" to name, "primary" to first) }))
        val env = json("CLOUD_API_KEY" to row(true, "cloud" to true, "plan" to false), "PLAN_API_KEY" to row(true, "plan" to true).apply { remove("provider_profiles") })
        assertEquals("PLAN_API_KEY", providerSavedKey(env, "plan"))
        assertEquals("CLOUD_API_KEY", providerSavedKey(env, "cloud"))
        env.getJSONObject("PLAN_API_KEY").put("is_set", false)
        assertEquals("only the borrowed one is saved: the new key still goes to its own", "PLAN_API_KEY", providerSavedKey(env, "plan"))
        env.getJSONObject("CLOUD_API_KEY").put("is_set", false)
        assertEquals("nothing saved", "", providerSavedKey(env, "plan"))
    }

    @Test fun anEndpointThatSharesARowIsFoundByItsOtherName() {
        val rows = listOf(json("slug" to "first", "aliases" to JSONArray(listOf("first", "second"))), json("slug" to "third"))
        assertEquals("first", providerRow(rows, "Second")?.getString("slug"))
        assertEquals("third", providerRow(rows, "third")?.getString("slug"))
        assertNull(providerRow(rows, "fourth"))
    }

    @Test fun oauthKeepsPollingTheSameFlowAfterATransientFailure() = runTest {
        var calls = 0
        val flow = oauthFlowFromStart("openai-codex", oauthStartJson())
        val finished = awaitProviderOAuth(flow) {
            when (++calls) {
                1 -> throw IOException("temporary")
                2 -> json("status" to "pending")
                else -> json("status" to "approved")
            }
        }
        assertEquals(3, calls)
        assertEquals(flow.sessionId, finished.sessionId)
        assertEquals(OAuthFlowStatus.Approved, finished.status)
    }

    @Test fun oauthStateParsesFlowWithoutKeepingTokenPreview() {
        val listing = json(
            "providers" to JSONArray()
                .put(json("id" to "openai-codex", "name" to "OpenAI Codex", "flow" to "device_code", "status" to json("logged_in" to true, "token_preview" to "fixture-token-tail")))
                .put(json("id" to "claude", "name" to "Claude", "flow" to "external", "status" to json("logged_in" to false))),
        )
        val rows = oauthProviderRows(listing)
        assertEquals(listOf("openai-codex", "claude"), rows.map { it.id })
        assertTrue(rows.first().connected)
        assertFalse(rows.first().toString().contains("fixture-token-tail"))
        assertFalse(canStartOAuth(rows.last()))

        val started = oauthFlowFromStart("openai-codex", oauthStartJson())
        assertEquals("session-1", started.sessionId)
        assertEquals("https://authsvc.example.invalid/start", started.authUrl)
        assertEquals(OAuthFlowStatus.Pending, started.status)
        assertEquals(OAuthFlowStatus.Approved, polledOAuthFlow(started, json("status" to "approved")).status)
    }
}
