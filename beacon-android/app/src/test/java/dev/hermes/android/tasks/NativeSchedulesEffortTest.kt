package dev.hermes.android.tasks

import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

class NativeSchedulesEffortTest {
    private suspend fun withServer(vararg responses: MockResponse, block: suspend (MockWebServer, BeaconClient) -> Unit) {
        val server = MockWebServer()
        responses.forEach { server.enqueue(it) }
        server.start()
        val client = BeaconClient(AuthContext("https://schedule.example.com", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val destination = server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
                chain.proceed(request.newBuilder().url(destination).build())
            }
        }
        try {
            block(server, client)
        } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    private fun createForm(effort: String? = null): JSONObject {
        val body = json(
            "name" to "Synthetic schedule",
            "prompt" to "Synthetic prompt",
            "deliver" to "local",
            "schedule" to "every 2h",
            "_timezone" to "UTC",
        )
        parseScheduleString("every 2h").formSeed(java.time.LocalDate.of(2026, 12, 20)).forEach { (key, value) -> body.put(key, value) }
        if (effort != null) body.put(SCHEDULE_EFFORT_FIELD, effort)
        return body
    }

    @Test fun createWithEffortPostsThenPutsThePin() = runBlocking {
        withServer(
            MockResponse().setBody("""{"id":"job-1","name":"Synthetic schedule"}"""),
            MockResponse().setBody("""{"id":"job-1","reasoning_effort":"high"}"""),
        ) { server, client ->
            NativeSchedules(client).call("/api/crons/create", emptyMap(), "POST", createForm("high"))

            val post = server.takeRequest(3, TimeUnit.SECONDS) ?: error("Missing create POST")
            val put = server.takeRequest(3, TimeUnit.SECONDS) ?: error("Missing effort PUT")
            assertEquals("POST", post.method)
            assertEquals("/api/cron/jobs", post.requestUrl!!.encodedPath)
            val postBody = JSONObject(post.body.readUtf8())
            assertFalse(postBody.has("reasoning_effort"))
            assertFalse(postBody.has(SCHEDULE_EFFORT_FIELD))

            assertEquals("PUT", put.method)
            assertEquals("/api/cron/jobs/job-1", put.requestUrl!!.encodedPath)
            val updates = JSONObject(put.body.readUtf8()).getJSONObject("updates")
            assertEquals(setOf("reasoning_effort"), updates.keys().asSequence().toSet())
            assertEquals("high", updates.getString("reasoning_effort"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun createWithoutAPinIssuesOnlyThePost() = runBlocking {
        withServer(MockResponse().setBody("""{"id":"job-1"}""")) { server, client ->
            NativeSchedules(client).call("/api/crons/create", emptyMap(), "POST", createForm(""))

            val post = server.takeRequest(3, TimeUnit.SECONDS) ?: error("Missing create POST")
            assertEquals("POST", post.method)
            val body = JSONObject(post.body.readUtf8())
            assertFalse(body.has("reasoning_effort"))
            assertFalse(body.has(SCHEDULE_EFFORT_FIELD))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun existingUpdateSendsChangedClearAndOmittedEffortCases() = runBlocking {
        withServer(
            MockResponse().setBody("{}"),
            MockResponse().setBody("{}"),
            MockResponse().setBody("{}"),
        ) { server, client ->
            suspend fun update(id: String, originalEffort: String, picked: String, originalName: String = "Same", name: String = "Same"): JSONObject {
                val original = json(
                    "name" to originalName,
                    "reasoning_effort" to originalEffort,
                    SCHEDULE_EFFORT_FIELD to originalEffort,
                )
                val body = json(
                    "job_id" to id,
                    "name" to name,
                    "reasoning_effort" to originalEffort,
                    "_original" to original,
                    SCHEDULE_EFFORT_FIELD to picked,
                )
                NativeSchedules(client).call("/api/crons/update", emptyMap(), "POST", body)
                val request = server.takeRequest(3, TimeUnit.SECONDS) ?: error("Missing update PUT")
                assertEquals("PUT", request.method)
                assertEquals("/api/cron/jobs/$id", request.requestUrl!!.encodedPath)
                return JSONObject(request.body.readUtf8()).getJSONObject("updates")
            }

            val changed = update("job-1", "low", "high")
            assertEquals(setOf("reasoning_effort"), changed.keys().asSequence().toSet())
            assertEquals("high", changed.getString("reasoning_effort"))

            val cleared = update("job-2", "high", "")
            assertEquals(setOf("reasoning_effort"), cleared.keys().asSequence().toSet())
            assertEquals("", cleared.getString("reasoning_effort"))
            assertFalse(cleared.isNull("reasoning_effort"))

            val unchanged = update("job-3", "low", "low", originalName = "Old", name = "New")
            assertEquals(setOf("name"), unchanged.keys().asSequence().toSet())
            assertEquals("New", unchanged.getString("name"))
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun createWithAnUnchangedFormPinStillPutsItOnTheNewJob() = runBlocking {
        withServer(
            MockResponse().setBody("""{"id":"job-1"}"""),
            MockResponse().setBody("""{"id":"job-1","reasoning_effort":"high"}"""),
        ) { server, client ->
            val body = createForm("high")
            body.put("_original", json("reasoning_effort" to "high", SCHEDULE_EFFORT_FIELD to "high"))
            NativeSchedules(client).call("/api/crons/create", emptyMap(), "POST", body)

            server.takeRequest(3, TimeUnit.SECONDS) ?: error("Missing create POST")
            val put = server.takeRequest(3, TimeUnit.SECONDS) ?: error("Missing effort PUT for a new job with an unchanged form pin")
            assertEquals("PUT", put.method)
            assertEquals("/api/cron/jobs/job-1", put.requestUrl!!.encodedPath)
            val updates = JSONObject(put.body.readUtf8()).getJSONObject("updates")
            assertEquals("high", updates.getString("reasoning_effort"))
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun malformedCreateResponseFailsInsteadOfDroppingThePin() = runBlocking {
        withServer(MockResponse().setBody("{}")) { server, client ->
            val failure = runCatching {
                NativeSchedules(client).call("/api/crons/create", emptyMap(), "POST", createForm("high"))
            }.exceptionOrNull()
            assertNotNull(failure)
            assertTrue(failure!!.message.orEmpty().contains("identity"))
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun aScheduleHermesMadeIsNotCalledFailedWhenOnlyItsLevelWasNotSet() = runBlocking {
        withServer(
            MockResponse().setBody("""{"id":"job-1"}"""),
            MockResponse().setResponseCode(400).setBody("""{"detail":"synthetic refusal"}"""),
        ) { server, client ->
            val answer = NativeSchedules(client).call("/api/crons/create", emptyMap(), "POST", createForm("high"))
            assertEquals("job-1", answer.getString("id"))
            assertTrue(answer.optBoolean("beacon_effort_not_set"))
            assertEquals(2, server.requestCount)
        }
    }
}
