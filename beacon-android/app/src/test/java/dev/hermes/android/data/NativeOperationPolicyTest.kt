package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import org.junit.Assert.*
import org.junit.Test
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger

class NativeOperationPolicyTest {
    @Test fun encodedToolsetNamesStillCannotEscapeTheHttpPathBoundary() {
        val client = BeaconClient(AuthContext("https://native.example", emptyList()))
        assertEquals("/api/tools/toolsets/mcp.research", client.url("/api/tools/toolsets/mcp.research").encodedPath)
        for (path in listOf("/api/tools/toolsets/%2e%2e", "/api/tools/toolsets/x%2F..%2Fauth", "/api/tools/toolsets/x%3Fsecret=1", "/api/tools/toolsets/%00")) {
            assertTrue(path, runCatching { client.url(path) }.isFailure)
        }
    }

    @Test fun supportedNativeHistoryAndProfileRoutesAreAllowed() {
        for (path in listOf(
            "/api/sessions",
            "/api/sessions/search",
            "/api/sessions/20261014_125947_0d8269",
            "/api/sessions/20261014_125947_0d8269/messages",
            "/api/sessions/20261014_125947_0d8269/timeline",
            "/api/sessions/20261014_125947_0d8269/latest-descendant",
            "/api/sessions/20261014_125947_0d8269/mutation-snapshot",
            "/api/profiles",
            "/api/profiles/active",
            "/api/auth/me",
            "/api/auth/ws-ticket",
        )) assertTrue(path, NativeOperationPolicy.direct(path, "GET"))

        for (path in listOf(
            "/api/sessions/x/delete",
            "/api/sessions/..",
            "/api/sessions/x/../messages",
            "/api/sessions/x/messages/../../auth/me",
            "/api/sessions/x/latest-descendant/extra",
            "/api/sessions/x/descendants",
            "/api/plugins/beaconx/mobile/bootstrap",
            "/api/mobile/bootstrap",
        )) assertFalse(path, NativeOperationPolicy.direct(path, "GET"))

        val client = BeaconClient(AuthContext("https://native.example", emptyList()))
        assertTrue(runCatching { client.url("/api/sessions/%2e%2e") }.isFailure)
        assertTrue(runCatching { client.url("/api/sessions/x%2F..%2Fauth") }.isFailure)
    }

    @Test fun sessionRoutesAreReadOnlyHttpGet() {
        for (path in listOf(
            "/api/sessions",
            "/api/sessions/search",
            "/api/sessions/session-a",
            "/api/sessions/session-a/messages",
            "/api/sessions/session-a/timeline",
            "/api/sessions/session-a/latest-descendant",
        )) {
            assertTrue("GET $path", NativeOperationPolicy.direct(path, "GET"))
            for (method in listOf("POST", "PUT", "PATCH", "DELETE", "get")) {
                if (method == "PATCH" && path == "/api/sessions/session-a") continue
                assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
            }
        }
        assertTrue("Other allowlisted routes retain their methods", NativeOperationPolicy.direct("/api/model/set", "POST"))
    }

    @Test fun singleMessageReadsAcceptOnlyPositiveSignedLongIds() {
        for (id in listOf("1", "41", Long.MAX_VALUE.toString())) {
            val path = "/api/sessions/session-a/messages/$id"
            assertTrue("GET $path", NativeOperationPolicy.direct(path, "GET"))
            for (method in listOf("POST", "PUT", "PATCH", "DELETE", "get")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }
        for (path in listOf(
            "/api/sessions/session-a/messages/0",
            "/api/sessions/session-a/messages/00",
            "/api/sessions/session-a/messages/01",
            "/api/sessions/session-a/messages/-1",
            "/api/sessions/session-a/messages/abc",
            "/api/sessions/session-a/messages/9223372036854775808",
            "/api/sessions/session-a/messages/10000000000000000000",
            "/api/sessions/session-a/messages/1/extra",
            "/api/sessions/session-a/messages/",
            "/api/sessions//messages/1",
        )) for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        assertTrue("around is still its existing GET page", NativeOperationPolicy.direct("/api/sessions/session-a/messages/around", "GET"))
    }

    @Test fun onlyAConversationsOwnSidebarPatchIsAllowed() {
        // Stock Hermes keeps the revision-checked pin fallback.
        assertTrue(NativeOperationPolicy.direct("/api/sessions/session-a", "PATCH"))
        for (path in listOf("/api/sessions", "/api/sessions/search", "/api/sessions/owner-backfill", "/api/sessions/session-a/messages", "/api/sessions/session-a/timeline"))
            assertFalse("PATCH " + path, NativeOperationPolicy.direct(path, "PATCH"))
    }

    @Test fun theHermesMediaRangeRouteIsReadOnly() {
        val path = "/api/files/stream"
        assertTrue(NativeOperationPolicy.direct(path, "GET"))
        assertTrue(NativeOperationPolicy.direct(path, "HEAD"))
        for (method in listOf("POST", "PUT", "PATCH", "DELETE")) assertFalse(NativeOperationPolicy.direct(path, method))
    }

    @Test fun hermesUpdateStatusReceiptAndProfileModelRoutesAreOpenWithTheirOwnMethodOnly() {
        assertTrue(NativeOperationPolicy.direct("/api/hermes/update", "POST"))
        for (method in listOf("GET", "PUT", "PATCH", "DELETE")) assertFalse("$method /api/hermes/update", NativeOperationPolicy.direct("/api/hermes/update", method))
        for (path in listOf("/api/actions/hermes-update/status", "/api/hermes/update/receipt")) {
            assertTrue("GET $path", NativeOperationPolicy.direct(path, "GET"))
            for (method in listOf("POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }
        // The gateway restart status is opened by settings trust batch 3; other action names and subpaths stay closed.
        assertTrue(NativeOperationPolicy.direct("/api/actions/gateway-restart/status", "GET"))
        for (method in listOf("POST", "PUT", "PATCH", "DELETE"))
            assertFalse("$method gateway-restart status", NativeOperationPolicy.direct("/api/actions/gateway-restart/status", method))
        for (path in listOf("/api/actions/hermes-update/status/extra", "/api/actions/hermes-update"))
            assertFalse(path, NativeOperationPolicy.direct(path, "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/profiles/work/model", "PUT"))
        for (method in listOf("GET", "POST", "PATCH", "DELETE")) assertFalse("$method model", NativeOperationPolicy.direct("/api/profiles/work/model", method))
        for (path in listOf("/api/profiles/../model", "/api/profiles/Work/model", "/api/profiles/work/model/x", "/api/profiles//model"))
            assertFalse(path, NativeOperationPolicy.direct(path, "PUT"))
        assertTrue(NativeOperationPolicy.direct("/api/model/options", "GET"))
        // A profile's instructions are read as well as written; its description and model are not read here.
        assertTrue(NativeOperationPolicy.direct("/api/profiles/work/soul", "GET"))
        for (path in listOf("/api/profiles/work/description", "/api/profiles/work/model")) assertFalse("GET $path", NativeOperationPolicy.direct(path, "GET"))
    }

    @Test fun clientBoundariesRejectSessionMutationsBeforeTransport() = runBlocking<Unit> {
        val requests = AtomicInteger()
        val client = BeaconClient(AuthContext("https://native.example", emptyList()), null) { builder ->
            builder.addInterceptor { chain ->
                requests.incrementAndGet()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val session = "/api/sessions/session-a"
            assertTrue(runCatching { client.request(session, method = "DELETE") }.isFailure)
            assertTrue(runCatching { client.nativeRequest(session, method = "DELETE") }.isFailure)
            assertTrue(runCatching { client.nativeGet(session, method = "DELETE") }.isFailure)
            assertTrue(runCatching { client.call(session, method = "DELETE") }.isFailure)
            assertTrue(runCatching { client.copyTo(session, ByteArrayOutputStream(), data = JSONObject()) }.isFailure)
            assertEquals(0, requests.get())
        } finally { client.closeNative() }
    }

    @Test fun oldRoutesCannotEscapeAdapter() {
        assertFalse(NativeOperationPolicy.direct("/api/chat/start", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/mobile/bootstrap", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/transcribe", "GET"))
        assertFalse(NativeOperationPolicy.direct("//foreign/api/model/info", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/model/info", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/tools/toolsets/mcp.research", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/plugins/beacon/mobile/bootstrap", "GET"))
    }

    @Test fun thePluginIsNeverUpdatedByGitPullFromThePhone() {
        // Every install, update and repair is the pinned install (PluginInstallTest); Hermes' own update route stays closed.
        for (path in listOf("/api/dashboard/agent-plugins/beacon/update", "/api/dashboard/agent-plugins/other/update", "/api/dashboard/agent-plugins/update-all",
                "/api/dashboard/agent-plugins/beacon/disable", "/api/dashboard/agent-plugins/beacon/update/"))
            for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
    }

    @Test fun profilesCanBeListedCreatedDescribedAndDeletedAndNothingElse() {
        assertTrue(NativeOperationPolicy.direct("/api/profiles", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/profiles", "POST"))
        for (method in listOf("PUT", "PATCH", "DELETE", "post")) assertFalse("$method /api/profiles", NativeOperationPolicy.direct("/api/profiles", method))
        // The sticky "active profile" is read-only: choosing a profile goes through the profile switch.
        assertTrue(NativeOperationPolicy.direct("/api/profiles/active", "GET"))
        for (method in listOf("POST", "PUT", "PATCH", "DELETE")) assertFalse("$method /api/profiles/active", NativeOperationPolicy.direct("/api/profiles/active", method))

        for (name in listOf("coder", "my-bot_2", "a", "9lives", "x".repeat(64))) {
            assertTrue("DELETE $name", NativeOperationPolicy.direct("/api/profiles/$name", "DELETE"))
            assertTrue("PATCH $name rename", NativeOperationPolicy.direct("/api/profiles/$name", "PATCH"))
            assertTrue("POST $name describe-auto", NativeOperationPolicy.direct("/api/profiles/$name/describe-auto", "POST"))
            assertTrue("PUT $name role", NativeOperationPolicy.direct("/api/profiles/$name/description", "PUT"))
            for (method in listOf("GET", "POST", "PUT", "delete")) assertFalse("$method $name", NativeOperationPolicy.direct("/api/profiles/$name", method))
            for (method in listOf("GET", "POST", "PATCH", "DELETE")) assertFalse("$method $name role", NativeOperationPolicy.direct("/api/profiles/$name/description", method))
            for (method in listOf("GET", "PUT", "PATCH", "DELETE")) assertFalse("$method $name describe-auto", NativeOperationPolicy.direct("/api/profiles/$name/describe-auto", method))
            // Owner, 4 Nov 2026: a profile's instructions are edited in the app, saved whole through Hermes' own route.
            assertTrue("PUT $name instructions", NativeOperationPolicy.direct("/api/profiles/$name/soul", "PUT"))
            // Lane NR: the same route is read to open a bot (Hermes' GET /api/profiles/{name}/soul), so the plugin keeps no bot-read route.
            assertTrue("GET $name instructions", NativeOperationPolicy.direct("/api/profiles/$name/soul", "GET"))
            for (method in listOf("POST", "PATCH", "DELETE")) assertFalse("$method $name instructions", NativeOperationPolicy.direct("/api/profiles/$name/soul", method))
        }
        // The built-in profile cannot be deleted from here (its role can be set); anything that is not a plain profile id is refused.
        assertFalse(NativeOperationPolicy.direct("/api/profiles/default", "DELETE"))
        assertFalse(NativeOperationPolicy.direct("/api/profiles/default", "PATCH"))
        assertTrue(NativeOperationPolicy.direct("/api/profiles/default/description", "PUT"))
        for (path in listOf(
            "/api/profiles/", "/api/profiles/Coder", "/api/profiles/-x", "/api/profiles/_x", "/api/profiles/x y", "/api/profiles/..", "/api/profiles/../auth/me",
            "/api/profiles/a/b", "/api/profiles/${"x".repeat(65)}", "/api/profiles/coder/soul/extra", "/api/profiles/coder/description/extra", "/api/profiles/sessions/pull-requests",
        )) for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
    }

    @Test fun deviceRoutesAllowOnlyTheirDeclaredMethods() {
        assertTrue(NativeOperationPolicy.direct("/api/plugins/beacon/devices/link", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/plugins/beacon/devices", "GET"))
        assertTrue("Remove all other phones", NativeOperationPolicy.direct("/api/plugins/beacon/devices", "DELETE"))
        assertTrue(NativeOperationPolicy.direct("/api/plugins/beacon/devices/device-123", "DELETE"))

        assertFalse(NativeOperationPolicy.direct("/api/plugins/beacon/devices/link", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/plugins/beacon/devices/../mobile/bootstrap", "DELETE"))
    }

    @Test fun providerCredentialAndOauthRoutesStayNarrow() {
        assertTrue(NativeOperationPolicy.direct("/api/env", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/env", "PUT"))
        assertFalse(NativeOperationPolicy.direct("/api/env", "DELETE"))
        assertFalse(NativeOperationPolicy.direct("/api/env/reveal", "POST"))
        val key = JSONObject().put("key", "OPENAI_API_KEY").put("value", "fixture-value").put("profile", "work").put("provider_setup", true)
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/env", key))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/env", JSONObject(key.toString()).put("extra", true)))

        assertTrue(NativeOperationPolicy.direct("/api/providers/validate", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/providers/validate", "GET"))
        val validate = JSONObject().put("key", "OPENAI_API_KEY").put("value", "fixture-value").put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/providers/validate", validate))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/providers/validate", JSONObject(validate.toString()).put("extra", true)))


        assertTrue(NativeOperationPolicy.direct("/api/providers/oauth", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/providers/oauth/openai-codex/start", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/providers/oauth/openai-codex/submit", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/providers/oauth/openai-codex/poll/session-1", "GET"))
        for (method in listOf("GET", "PUT", "DELETE")) {
            assertFalse(method + " start", NativeOperationPolicy.direct("/api/providers/oauth/openai-codex/start", method))
            assertFalse(method + " submit", NativeOperationPolicy.direct("/api/providers/oauth/openai-codex/submit", method))
        }
        for (method in listOf("POST", "PUT", "DELETE"))
            assertFalse(method + " poll", NativeOperationPolicy.direct("/api/providers/oauth/openai-codex/poll/session-1", method))
        val submit = JSONObject().put("session_id", "session-1").put("code", "fixture-code").put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/providers/oauth/openai-codex/submit", submit))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/providers/oauth/openai-codex/submit", JSONObject(submit.toString()).put("extra", true)))
        assertFalse(NativeOperationPolicy.direct("/api/providers/oauth/openai-codex/extra", "GET"))
    }

    @Test fun mcpAndSkillsHubRoutesStayNarrow() {
        assertTrue(NativeOperationPolicy.direct("/api/mcp/servers", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/mcp/servers", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/mcp/servers", "PUT"))
        assertFalse(NativeOperationPolicy.direct("/api/mcp/servers", "DELETE"))
        assertTrue(NativeOperationPolicy.direct("/api/mcp/servers/example-oauth", "DELETE"))
        assertTrue(NativeOperationPolicy.direct("/api/mcp/servers/example-oauth/test", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/mcp/servers/example-oauth/auth", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/mcp/servers/example-oauth/enabled", "PUT"))
        assertTrue(NativeOperationPolicy.direct("/api/mcp/servers/example-oauth/tools", "PUT"))
        assertFalse(NativeOperationPolicy.direct("/api/mcp/servers/example-oauth/enabled", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/mcp/servers/example-oauth/tools", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/mcp/servers/example-oauth/other", "PUT"))
        assertTrue(NativeOperationPolicy.direct("/api/mcp/oauth/flows/flow-1", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/mcp/oauth/flows/flow-1", "DELETE"))
        assertFalse(NativeOperationPolicy.direct("/api/mcp/oauth/flows/flow-1", "POST"))

        val server = JSONObject().put("name", "example-oauth").put("url", "https://example.com/mcp").put("auth", "oauth").put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/mcp/servers", server))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/mcp/servers", JSONObject(server.toString()).put("extra", true)))
        val enabled = JSONObject().put("enabled", false).put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/mcp/servers/example-oauth/enabled", enabled))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/mcp/servers/example-oauth/enabled", JSONObject(enabled.toString()).put("enabled", "false")))
        val tools = JSONObject().put("exclude", org.json.JSONArray().put("write")).put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/mcp/servers/example-oauth/tools", tools))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/mcp/servers/example-oauth/tools", JSONObject(tools.toString()).put("include", org.json.JSONArray())))

        assertTrue(NativeOperationPolicy.direct("/api/actions/skills-install-example-abcdef12/status", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/actions/skills-update/status", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/actions/skills-update/status", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/actions/skills-uninstall-example-abcdef12/status", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/actions/skills-uninstall-example-abcdef12/status", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/actions/skills-uninstall-example/status", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/skills/hub/sources", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/skills/hub/search", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/skills/hub/updates", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/skills/hub/preview", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/skills/hub/install", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/skills/hub/uninstall", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/skills/hub/update", "POST"))
        assertFalse(NativeOperationPolicy.direct("/api/skills/hub/install", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/skills/hub/uninstall", "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/skills/hub/search", "POST"))
        val install = JSONObject().put("identifier", "official/git/git-open").put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/skills/hub/install", install))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/skills/hub/install", JSONObject(install.toString()).put("extra", true)))
        val uninstall = JSONObject().put("name", "git-open").put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/skills/hub/uninstall", uninstall))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/skills/hub/uninstall", JSONObject(uninstall.toString()).put("extra", true)))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/skills/hub/uninstall", JSONObject().put("profile", "work")))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/skills/hub/uninstall", JSONObject().put("name", "git-open").put("profile", "bad profile")))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/skills/hub/uninstall", JSONObject().put("name", "../git-open").put("profile", "work")))
        val update = JSONObject().put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/skills/hub/update", update))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/skills/hub/update", JSONObject(update.toString()).put("extra", true)))
    }

    @Test fun settingsReadsAndWritesUseOnlyTheirPinnedMethodsAndBodies() = runBlocking<Unit> {
        assertTrue(NativeOperationPolicy.direct(HERMES_SETTINGS_PATH, "GET"))
        for (method in listOf("POST", "PUT", "PATCH", "DELETE")) assertFalse("$method settings", NativeOperationPolicy.direct(HERMES_SETTINGS_PATH, method))
        for (path in listOf("$HERMES_SETTINGS_PATH/", "$HERMES_SETTINGS_PATH/extra", "$HERMES_SETTINGS_PATH/mobile")) {
            for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }

        // The phone writes config and never reads it: GET /api/config answers with the unredacted config.
        for (path in listOf("/api/model/auxiliary", "/api/model/auxiliary/extra", "/api/model/auxiliary2")) {
            for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }
        assertFalse("GET config", NativeOperationPolicy.direct("/api/config", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/config", "PUT"))
        for (method in listOf("POST", "PATCH", "DELETE")) assertFalse("$method config", NativeOperationPolicy.direct("/api/config", method))
        for (path in listOf("/api/config/raw", "/api/config/schema", "/api/config/issues", "/api/config/defaults")) {
            for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }
        for (method in listOf("GET", "PUT", "PATCH", "DELETE")) assertFalse("$method model set", NativeOperationPolicy.direct("/api/model/set", method))
        assertTrue(NativeOperationPolicy.direct("/api/model/set", "POST"))

        val save = JSONObject().put("scope", "auxiliary").put("task", "vision").put("provider", "openai")
            .put("model", "gpt-4o-mini").put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/model/set", save))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/model/set", JSONObject(save.toString()).put("reasoning_effort", "high")))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/model/set", JSONObject(save.toString()).put("reasoning_effort", JSONObject.NULL)))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/model/set", JSONObject(save.toString()).put("confirm_expensive_model", true)))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/model/set", JSONObject(save.toString()).put("confirm_expensive_model", false)))
        val reset = JSONObject().put("scope", "auxiliary").put("task", "__reset__").put("provider", "")
            .put("model", "").put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/model/set", reset))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/model/set", JSONObject(reset.toString()).put("reasoning_effort", "low")))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/model/set", JSONObject(reset.toString()).put("provider", "openai")))
        for (bad in listOf(
            JSONObject(), null,
            JSONObject(save.toString()).put("api_key", "synthetic-secret-key"),
            JSONObject(save.toString()).put("base_url", "https://secret-base.invalid"),
            JSONObject(save.toString()).put("extra", true),
            JSONObject(save.toString()).put("scope", "main"),
            JSONObject(save.toString()).put("task", "unknown"),
            JSONObject(save.toString()).put("profile", "Work"),
            JSONObject(save.toString()).put("profile", "work\n"),
            JSONObject(save.toString()).put("reasoning_effort", "very-high"),
            JSONObject(save.toString()).apply { remove("model") },
            JSONObject(save.toString()).apply { remove("provider") },
        )) assertFalse(bad?.toString() ?: "null", NativeOperationPolicy.installBodyAllowed("/api/model/set", bad))

        val config = JSONObject().put("config", JSONObject().put("memory", JSONObject().put("write_approval", true))).put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", config))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", null))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
            .put("config", JSONObject().put("model", JSONObject().put("context_length", 8192))).put("profile", "work")))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
            .put("config", JSONObject().put("moa", JSONObject().put("save_traces", true))).put("profile", "work")))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
            .put("config", JSONObject().put("agent", JSONObject().put("reasoning_effort", ""))).put("profile", "work")))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
            .put("config", JSONObject().put("agent", JSONObject().put("reasoning_effort", "persistent"))).put("profile", "work")))
        val helper = JSONObject().put("provider", "openai").put("model", "judge").put("reasoning_effort", "low").put("enabled", true)
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
            .put("config", JSONObject().put("auxiliary", JSONObject().put("goal_judge", JSONObject(helper.toString())))).put("profile", "work")))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
            .put("config", JSONObject().put("fallback_providers", org.json.JSONArray().put(JSONObject().put("provider", "openai").put("model", "gpt"))))
            .put("profile", "work")))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
            .put("config", JSONObject().put("tts", JSONObject().put("openai", JSONObject().put("voice", "alloy")))).put("profile", "work")))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
            .put("config", JSONObject().put("tts", JSONObject().put("elevenlabs", JSONObject().put("model_id", "eleven")))).put("profile", "work")))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
            .put("config", JSONObject().put("tts", JSONObject().put("provider", "edge"))).put("profile", "work")))
        for (mode in listOf("off", "natural", "custom")) {
            assertTrue("human_delay.mode=$mode", NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
                .put("config", JSONObject().put("human_delay", JSONObject().put("mode", mode))).put("profile", "work")))
        }
        for (mode in listOf("typing", "fixed", "Natural")) {
            assertFalse("human_delay.mode=$mode", NativeOperationPolicy.installBodyAllowed("/api/config", JSONObject()
                .put("config", JSONObject().put("human_delay", JSONObject().put("mode", mode))).put("profile", "work")))
        }

        for (bad in listOf(
            JSONObject(config.toString()).put("extra", true),
            JSONObject(config.toString()).put("api_key", "synthetic-secret-key"),
            JSONObject(config.toString()).put("profile", "Work"),
            JSONObject(config.toString()).put("profile", ""),
            JSONObject().put("config", JSONObject()).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("memory", JSONObject().put("write_approval", true))
                .put("display", JSONObject().put("show_cost", true))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("security", JSONObject().put("allow_private_urls", true)
                .put("api_key", "synthetic-secret-key"))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("auxiliary", JSONObject().put("goal_judge", JSONObject(helper.toString())
                .put("api_key", "synthetic-secret-key")))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("fallback_providers", org.json.JSONArray().put(JSONObject()
                .put("provider", "openai").put("model", "gpt").put("base_url", "https://secret-base.invalid")))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("tts", JSONObject().put("openai", JSONObject().put("voice_id", "wrong-provider-field")))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("tts", JSONObject().put("unknown", JSONObject().put("voice", "x")))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("tts", JSONObject().put("edge", JSONObject().put("model", "wrong-provider-field")))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("moa", JSONObject().put("presets", JSONObject()))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("moa", JSONObject().put("trace_dir", "C:/private-traces"))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("auxiliary", JSONObject().put("vision", JSONObject().put("provider", "openai")))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("display", JSONObject().put("personality", "pirate"))).put("profile", "work"),
            JSONObject().put("config", JSONObject().put("agent", JSONObject().put("reasoning_effort", "turbo"))).put("profile", "work"),
        )) assertFalse(bad.toString(), NativeOperationPolicy.installBodyAllowed("/api/config", bad))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/config",
            JSONObject().put("config", JSONObject().put("agent", JSONObject().put("reasoning_effort", "high"))).put("profile", "work")))

        val requests = AtomicInteger()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "work", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                requests.incrementAndGet()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            assertTrue(runCatching { client.nativeGet(HERMES_SETTINGS_PATH, method = "POST") }.isFailure)
            assertTrue(runCatching { client.nativeRequest("/api/model/set", "POST", JSONObject(save.toString()).put("api_key", "synthetic-secret-key")) }.isFailure)
            assertTrue(runCatching { client.nativeRequest("/api/config", "PUT", JSONObject(config.toString()).put("extra", true)) }.isFailure)
            assertEquals(0, requests.get())
        } finally { client.closeNative() }
    }

    @Test fun theReleaseBeforeARenameNamesOneProfile() {
        assertTrue(NativeOperationPolicy.direct(PROFILE_RELEASE_PATH, "POST"))
        for (method in listOf("GET", "PUT", "PATCH", "DELETE")) assertFalse(method, NativeOperationPolicy.direct(PROFILE_RELEASE_PATH, method))
        assertTrue(NativeOperationPolicy.installBodyAllowed(PROFILE_RELEASE_PATH, JSONObject().put("profile", "work")))
        for (bad in listOf(null, JSONObject(), JSONObject().put("profile", "../work"), JSONObject().put("profile", "work").put("auto", true)))
            assertFalse("$bad", NativeOperationPolicy.installBodyAllowed(PROFILE_RELEASE_PATH, bad))
    }

    @Test fun profileRenameDescribeAutoAndPairingRoutesStayNarrow() {
        assertTrue(NativeOperationPolicy.direct("/api/profiles/work", "PATCH"))
        for (method in listOf("GET", "POST", "PUT")) assertFalse("$method profile", NativeOperationPolicy.direct("/api/profiles/work", method))
        assertTrue(NativeOperationPolicy.direct("/api/profiles/work/describe-auto", "POST"))
        for (method in listOf("GET", "PUT", "PATCH", "DELETE")) assertFalse("$method describe", NativeOperationPolicy.direct("/api/profiles/work/describe-auto", method))
        for (path in listOf("/api/profiles/Work", "/api/profiles/work/renamed", "/api/profiles/work/describe-auto/extra")) {
            for (method in listOf("PATCH", "POST")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }
        val rename = JSONObject().put("new_name", "renamed-work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/profiles/work", rename))
        for (bad in listOf(
            JSONObject(rename.toString()).put("extra", true),
            JSONObject(rename.toString()).put("new_name", "Bad Name"),
            JSONObject(rename.toString()).put("new_name", "default"),
            JSONObject().put("new_name", ""),
        )) assertFalse(bad.toString(), NativeOperationPolicy.installBodyAllowed("/api/profiles/work", bad))
        for (overwrite in listOf(true, false)) {
            val describe = JSONObject().put("overwrite", overwrite)
            assertTrue(NativeOperationPolicy.installBodyAllowed("/api/profiles/work/describe-auto", describe))
            assertFalse(NativeOperationPolicy.installBodyAllowed("/api/profiles/work/describe-auto", JSONObject(describe.toString()).put("extra", true)))
        }
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/profiles/work/describe-auto", JSONObject().put("overwrite", "true")))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/profiles/work/describe-auto", null))

        assertTrue(NativeOperationPolicy.direct("/api/pairing", "GET"))
        for (method in listOf("POST", "PUT", "PATCH", "DELETE")) assertFalse("$method pairing", NativeOperationPolicy.direct("/api/pairing", method))
        assertTrue(NativeOperationPolicy.direct("/api/pairing/approve", "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/pairing/clear-pending", "POST"))
        for (path in listOf("/api/pairing/approve", "/api/pairing/clear-pending")) {
            for (method in listOf("GET", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }
        // 243: an approved person can be removed, by exactly their platform and id.
        assertTrue(NativeOperationPolicy.direct("/api/pairing/revoke", "POST"))
        for (method in listOf("GET", "PUT", "PATCH", "DELETE")) assertFalse("$method revoke", NativeOperationPolicy.direct("/api/pairing/revoke", method))
        val revoke = JSONObject().put("platform", "telegram").put("user_id", "fixture-user").put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/pairing/revoke", revoke))
        for (bad in listOf(
            JSONObject(revoke.toString()).put("extra", true),
            JSONObject(revoke.toString()).put("user_id", ""),
            JSONObject(revoke.toString()).put("platform", ""),
            JSONObject(revoke.toString()).put("profile", "Work"),
            JSONObject(revoke.toString()).apply { remove("profile") },
            null,
        )) assertFalse(bad?.toString() ?: "null", NativeOperationPolicy.installBodyAllowed("/api/pairing/revoke", bad))
        for (path in listOf("/api/pairing/revoke/extra", "/api/pairing/approve/extra", "/api/pairing/clear-pending/extra", "/api/pairing/requests")) {
            for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }
        val approve = JSONObject().put("platform", "telegram").put("request_id", "request-1").put("profile", "work")
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/pairing/approve", approve))
        for (bad in listOf(
            JSONObject(approve.toString()).put("extra", true),
            JSONObject(approve.toString()).put("api_key", "synthetic-secret-key"),
            JSONObject(approve.toString()).put("profile", "Work"),
            JSONObject(approve.toString()).put("platform", ""),
            JSONObject(approve.toString()).put("request_id", ""),
            JSONObject(approve.toString()).apply { remove("profile") },
            null,
        )) assertFalse(bad?.toString() ?: "null", NativeOperationPolicy.installBodyAllowed("/api/pairing/approve", bad))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/pairing/clear-pending", null))
        assertTrue(NativeOperationPolicy.installBodyAllowed("/api/pairing/clear-pending", JSONObject()))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/pairing/clear-pending", JSONObject().put("extra", true)))
        assertFalse(NativeOperationPolicy.installBodyAllowed("/api/pairing/clear-pending", JSONObject().put("profile", "work")))
    }

    @Test fun nativeCatalogHonorsHermesAliasesRetiredNamesAndAvailability() {
        val catalog = JSONObject("""{
          "pairs": [["/context", "Context"], ["/billing", "Billing"], ["/pause", "Pause"], ["/tools", "Tools"], ["/rollback", "Roll back"], ["/project-skill", "A skill"]],
          "canon": {"/CTX": "/context", "/old-rollback": "/rollback"},
          "retired": {"/heartbeat": "Use /loop instead."}, "skills": {"/project-skill": {}},
          "commands": {"/billing": {"slash_exec": true}, "/pause": {"slash_exec": true}, "/tools": {"slash_exec": false}, "/rollback": {"slash_exec": false}}
        }""")
        fun rows() = JSONObject().put("commands", nativeCatalogCommands(catalog, shared = true)).rows("commands")
        val byName = rows().associateBy { it.getString("name") }
        assertEquals("context", byName.getValue("ctx").getString("canonical"))
        assertEquals("Use /loop instead.", byName.getValue("heartbeat").getString("description"))
        assertTrue(byName.getValue("project-skill").getBoolean("skill"))
        assertEquals(listOf("context", "billing", "pause", "tools", "project-skill", "ctx", "heartbeat"),
            dev.hermes.android.ui.mobileSlashCommands(rows()).map { it.getString("name") })
        catalog.remove("commands")
        assertTrue(dev.hermes.android.ui.mobileSlashCommands(rows()).any { it.getString("name") == "rollback" })
    }

    @Test fun terminalOnlyCommandsFollowCanonicalNamesAndExplicitHermesVerdicts() {
        val catalog = JSONObject("""{
          "pairs": [["/statusbar", "Status bar"], ["/timestamps", "Timestamps"], ["/prompt", "Editor"], ["/quit", "Exit"], ["/logs", "Logs"], ["/verbose", "Tool output"]],
          "canon": {"/sb": "/statusbar", "/ts": "/timestamps", "/compose": "/prompt", "/exit": "/quit"},
          "commands": {"/verbose": {"slash_exec": true}}
        }""")
        fun names(shared: Boolean) = dev.hermes.android.ui.mobileSlashCommands(
            JSONObject().put("commands", nativeCatalogCommands(catalog, shared)).rows("commands")).map { it.string("name") }
        assertEquals("Hermes can offer a formerly terminal-only command", listOf("verbose"), names(true))
        assertTrue("Legacy fallback hides the canonical desktop commands and their aliases", names(false).isEmpty())
        catalog.getJSONObject("commands").put("/statusbar", json("slash_exec" to true))
        assertEquals("The explicit verdict also reaches a canonical alias", listOf("statusbar", "verbose", "sb"), names(true))
        catalog.put("categories", JSONArray().put(json("name" to "Plugin commands", "pairs" to JSONArray().put(JSONArray(listOf("/logs", "Logs"))))))
        catalog.put("skills", json("/statusbar" to JSONObject()))
        catalog.getJSONObject("commands").put("/statusbar", json("slash_exec" to false))
        assertEquals("Own commands and skills can use the same names", listOf("statusbar", "logs", "verbose", "sb"), names(true))
    }
}
