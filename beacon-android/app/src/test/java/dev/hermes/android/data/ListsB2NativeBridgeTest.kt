package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rows 360 and 361: the native bridge keeps the metadata the phone needs to draw model facts. */
class ListsB2NativeBridgeTest {
    @Test fun modelsBridgeKeepsCapabilitiesPricingFeaturedUsageAndModels() = runBlocking {
        val f = NativeOperationsTest.Fixture()
        try {
            f.modelInventoryOverride = json(
                "providers" to JSONArray().put(json(
                    "slug" to "fixture-provider",
                    "name" to "Fixture Provider",
                    "aliases" to JSONArray(listOf("fixture")),
                    "models" to JSONArray(listOf("model-a", "model-b", "model-c")),
                    "capabilities" to json(
                        "model-a" to json(
                            "fast" to true,
                            "reasoning" to true,
                            "reasoning_efforts" to JSONArray(listOf("low", "high")),
                            "can_disable_reasoning" to false,
                        ),
                    ),
                    "pricing" to json(
                        "model-b" to json("free" to true),
                        "model-c" to json("input" to "${'$'}3.00", "output" to "${'$'}15.00", "discount_percent" to 20),
                    ),
                    "featured_models" to JSONArray(listOf("model-a")),
                    "usage_multipliers" to json("model-a" to 3),
                    "usage_free_models" to JSONArray(listOf("model-b")),
                )),
            )
            val group = f.client.get("/api/models").rows("groups").single()
            assertEquals(listOf("model-a", "model-b", "model-c"), group.rows("models").map { it.string("id") })
            assertEquals(listOf("model-a", "model-b", "model-c"), group.rows("models").map { it.string("label") })
            val caps = group.getJSONObject("capabilities").getJSONObject("model-a")
            assertTrue(caps.getBoolean("fast"))
            assertTrue(caps.getBoolean("reasoning"))
            assertEquals(listOf("low", "high"), caps.getJSONArray("reasoning_efforts").let { a -> (0 until a.length()).map(a::getString) })
            assertFalse(caps.getBoolean("can_disable_reasoning"))
            assertTrue(group.getJSONObject("pricing").getJSONObject("model-b").getBoolean("free"))
            assertEquals("${'$'}3.00", group.getJSONObject("pricing").getJSONObject("model-c").getString("input"))
            assertEquals(20, group.getJSONObject("pricing").getJSONObject("model-c").getInt("discount_percent"))
            assertEquals("model-a", group.getJSONArray("featured_models").getString(0))
            assertEquals(3, group.getJSONObject("usage_multipliers").getInt("model-a"))
            assertEquals("model-b", group.getJSONArray("usage_free_models").getString(0))
        } finally {
            f.client.closeNative()
        }
    }

    @Test fun reasoningBridgeCopiesDeclaredAndDisableFactsAndFailsOpenOnAnOlderPlugin() = runBlocking {
        val f = NativeOperationsTest.Fixture()
        try {
            f.capabilityResponse = json(
                "reasoning_options" to JSONArray(listOf("none", "low", "medium")),
                "reasoning_known" to true,
                "reasoning_efforts_declared" to true,
                "can_disable_reasoning" to false,
            )
            val fresh = f.client.get("/api/reasoning", mapOf("session_id" to "stored-a", "model" to "model-a", "provider" to "fixture"))
            assertEquals(listOf("none", "low", "medium"), fresh.getJSONArray("options").let { a -> (0 until a.length()).map(a::getString) })
            assertTrue(fresh.getBoolean("known"))
            assertTrue(fresh.getBoolean("reasoning_efforts_declared"))
            assertFalse(fresh.getBoolean("can_disable_reasoning"))

            f.capabilityResponse = json(
                "reasoning_options" to JSONArray(listOf("low")),
                "reasoning_known" to true,
            )
            val older = f.client.get("/api/reasoning", mapOf("session_id" to "stored-a", "model" to "model-a", "provider" to "fixture"))
            assertEquals(listOf("low"), older.getJSONArray("options").let { a -> (0 until a.length()).map(a::getString) })
            assertTrue(older.getBoolean("known"))
            assertTrue(older.isNull("reasoning_efforts_declared"))
            assertTrue(older.isNull("can_disable_reasoning"))
        } finally {
            f.client.closeNative()
        }
    }

    @Test fun canonicalProjectNewChatCarriesExplicitMembershipEvenWithoutAFolder() {
        val canonical = nativeCreateParams(json("project_id" to "p_project"), canonical = true)
        assertEquals("p_project", canonical.getString("project_id"))
        assertFalse(canonical.has("cwd"))
        val legacy = nativeCreateParams(json("project_id" to "p_project", "workspace" to "C:/synthetic-project"), canonical = false)
        assertFalse(legacy.has("project_id"))
        assertEquals("C:/synthetic-project", legacy.getString("cwd"))
    }

    @Test fun canonicalProjectCreateChecksTheStoredFiling() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            f.onRpc = { method, _ -> if (method == "session.create") json("session_id" to "stored-a", "stored_session_id" to "stored-a", "session_key" to "stored-a", "messages" to JSONArray(), "info" to json("profile_name" to "default")) else null }
            f.sessionRowOverride = json("id" to "stored-a", "profile" to "default", "project_id" to "p_project")
            f.client.post("/api/session/new", json("project_id" to "p_project"))
            assertEquals("p_project", f.calls.single { it.string("method") == "session.create" }.getJSONObject("params").string("project_id"))
            assertTrue(f.httpRequests.any { it.url.encodedPath == "/api/sessions/stored-a" })
            f.sessionRowOverride = json("id" to "stored-a", "profile" to "default", "project_id" to "p_other")
            assertTrue(runCatching { f.client.post("/api/session/new", json("project_id" to "p_project")) }.isFailure)
        } finally { f.client.closeNative() }
    }

    @Test fun olderCanonicalCreateFallsBackOnlyWhenProjectFieldIsRefused() = runBlocking {
        assertTrue(createRefusedField(ApiFailure(4001, "invalid_params", data = json("fields" to JSONArray(listOf("params.project_id")))), "project_id"))
        assertFalse(createRefusedField(ApiFailure(4001, "invalid_params", data = json("fields" to JSONArray(listOf("params.title")))), "project_id"))
        assertTrue(createRefusedField(ApiFailure(4000, "invalid params for session.create: project_id: Extra inputs are not permitted"), "project_id"))
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            f.onRpc = { method, params ->
                if (method != "session.create") null
                else if (params.has("project_id")) json("error" to json("code" to 4001, "message" to "invalid_params", "data" to json("fields" to JSONArray(listOf("params.project_id")))))
                else json("session_id" to "stored-a", "stored_session_id" to "stored-a", "session_key" to "stored-a", "messages" to JSONArray(), "info" to json("profile_name" to "default"))
            }
            f.client.post("/api/session/new", json("project_id" to "p_project", "workspace" to "C:/synthetic-project"))
            val creates = f.calls.filter { it.string("method") == "session.create" }.map { it.getJSONObject("params") }
            assertEquals(2, creates.size)
            assertEquals("p_project", creates.first().string("project_id"))
            assertFalse(creates.last().has("project_id"))
            assertEquals("C:/synthetic-project", creates.last().string("cwd"))
        } finally { f.client.closeNative() }
    }

    @Test fun projectNewChatCarriesTheProjectFolderWithoutStampingAnExplicitProjectId() {
        val params = nativeCreateParams(json("project_id" to "project-a", "workspace" to "C:/synthetic-project", "worktree" to false))
        assertEquals("C:/synthetic-project", params.string("cwd"))
        assertTrue(params.getBoolean("cwd_explicit"))
        assertFalse(params.has("project_id"))
        assertFalse(dev.hermes.android.plainChatRequest(json("project_id" to "project-a", "workspace" to "C:/synthetic-project")))
    }

    @Test fun projectNewChatSendsTheProjectFolderAndExplicitCwdOverTheBridge() = runBlocking {
        val f = NativeOperationsTest.Fixture()
        try {
            val created = f.client.post("/api/session/new", json("project_id" to "project-a", "workspace" to "C:/synthetic-project"))
            assertTrue(created.getBoolean("acknowledged_shell"))
            val params = f.calls.single { it.optString("method") == "session.create" }.getJSONObject("params")
            assertEquals("C:/synthetic-project", params.getString("cwd"))
            assertTrue(params.getBoolean("cwd_explicit"))
            assertFalse(params.has("project_id"))
        } finally {
            f.client.closeNative()
        }
    }
}
