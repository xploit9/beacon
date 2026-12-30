package dev.hermes.android.ui

import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 438: every checkup route is a profile-labelled request to the assistant's profile, not the open chat's. */
class CheckupProfileTest {
    private data class Call(val method: String, val path: String, val profile: String, val query: String, val body: JSONObject)

    private fun fixture(): Pair<BeaconClient, MutableList<Call>> {
        val calls = mutableListOf<Call>()
        val client = BeaconClient(
            AuthContext("https://beacon.example", emptyList(), owner = "owner", profile = "academic", nativeProvider = "basic"),
            null,
        ) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val bytes = request.body?.let { body -> Buffer().also(body::writeTo).readUtf8() }.orEmpty()
                val parsed = bytes.takeIf(String::isNotBlank)?.let(::JSONObject) ?: JSONObject()
                calls += Call(
                    method = request.method,
                    path = request.url.encodedPath,
                    profile = (request.url.queryParameter("beacon_profile") ?: request.url.queryParameter("profile")).orEmpty(),
                    query = request.url.encodedQuery.orEmpty(),
                    body = parsed,
                )
                val answer = when {
                    request.url.encodedPath.endsWith("/tasks/capabilities") -> json("checkups_ready" to true)
                    request.url.encodedPath == "/api/cron/jobs" -> json("items" to JSONArray())
                    else -> json("ok" to true)
                }
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("Test")
                    .body(answer.toString().toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }
        return client to calls
    }

    @Test fun theAssistantsModelMenusReadTheAssistantsProfileWhileAnotherIsOpen() = runBlocking {
        val (source, calls) = fixture()
        try {
            val assistant = source.forAuthorizedProfile("default")
            try { assistant.get(dev.hermes.android.data.MODEL_CATALOG_PATH) } finally { assistant.closeNative() }
            assertEquals("/api/model/options" to "default", calls.single().path to calls.single().profile)
            fun list(id: String) = json("groups" to JSONArray().put(json("provider_id" to id)))
            val data = mapOf("picker:models" to list("research-only"), "providers:models:default" to list("home-only"))
            assertEquals("home-only", assistantModelGroups(data, "default", "academic").single().optString("provider_id"))
            assertEquals("research-only", assistantModelGroups(data, "academic", "academic").single().optString("provider_id"))
        } finally { source.closeNative() }
    }

    @Test fun everyCheckupRouteUsesTheAssistantProfileWhileAnotherProfileIsActive() = runBlocking {
        val (source, calls) = fixture()
        try {
            assertEquals("academic", source.scope.profile)
            fetchCheckupCapabilities(source, "default")
            fetchCheckupCrons(source, "default")
            updateCheckups(source, "default", CHECKUP_ACTIONS_PATH, JSONObject())
            updateCheckups(source, "default", CHECKUP_ACTIONS_PATH, json("cadence" to "daily"))
            updateCheckups(source, "default", "/api/crons/resume", json("job_id" to "checkups-job"))
            updateCheckups(source, "default", "/api/crons/delete", json("job_id" to "checkups-job"))

            val shape = calls.map { Triple(it.method, it.path, it.profile) }
            assertEquals(
                listOf(
                    Triple("GET", "/api/plugins/beacon/mobile/tasks/capabilities", "default"),
                    Triple("GET", "/api/cron/jobs", "default"),
                    Triple("POST", "/api/plugins/beacon/mobile/tasks/checkups", "default"),
                    Triple("POST", "/api/plugins/beacon/mobile/tasks/checkups", "default"),
                    Triple("POST", "/api/cron/jobs/checkups-job/resume", "default"),
                    Triple("DELETE", "/api/cron/jobs/checkups-job", "default"),
                ),
                shape,
            )
            assertTrue("Capabilities carry only the plugin profile", calls[0].query == "beacon_profile=default")
            assertTrue("Crons use Hermes' profile query", calls[1].query == "profile=default")
            assertTrue("Install carries the plugin profile", calls[2].query == "beacon_profile=default")
            assertTrue("Cadence carries the plugin profile", calls[3].query == "beacon_profile=default")
            assertTrue("Resume carries Hermes' profile query", calls[4].query == "profile=default")
            assertTrue("Delete carries Hermes' profile query", calls[5].query == "profile=default")
            assertFalse(calls.any { it.profile == "academic" || it.query.contains("academic") })
        } finally {
            source.closeNative()
        }
    }
}
