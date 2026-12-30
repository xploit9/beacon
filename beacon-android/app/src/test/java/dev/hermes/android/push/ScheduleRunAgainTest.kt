package dev.hermes.android.push

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.tasks.NativeSchedules
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 409 and 495: Run again on a result notice and on the schedule screens, against the answers Hermes really gives (hermes_cli/web_routers/cron.py
 * `_trigger_cron_job_sync`, cron/jobs.py `list_jobs`). Synthetic ids only.
 */
class ScheduleRunAgainTest {
    private val sent = java.util.concurrent.CopyOnWriteArrayList<String>()

    private fun job(lastRun: String = "2026-12-22T10:00:00+04:00", live: String = "null", state: String = "scheduled", enabled: Boolean = true) =
        """{"id":"task-a","name":"Morning summary","enabled":$enabled,"state":"$state","last_run_at":"$lastRun","next_run_at":"2026-12-23T10:00:00+04:00",""" +
            """"profile":"default","profile_name":"default","hermes_home":"/synthetic/.hermes","is_default_profile":true,"scheduler_heartbeat_age_s":3.0,""" +
            """"latest_execution":null,"live_execution":$live}"""

    private val runningExecution = """{"id":"execution-1","job_id":"task-a","status":"running"}"""

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    /** [trigger] answers the POST; [lists] answer the job list in turn, the last one for every later read. An empty one is unreadable. */
    private fun run(trigger: MockResponse, vararg lists: String, answerMillis: Long = 5_000, allowed: Boolean = true,
                    leaves: Boolean = true, onSent: () -> Unit = {}, limitMillis: Long = 20_000,
                    ask: suspend (NativeSchedules) -> String = { it.run("task-a", { allowed }, onSent, answerMillis).name }): String? = runBlocking {
        var reads = 0
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.encodedPath
                sent.add("${request.method} $path?${request.requestUrl!!.encodedQuery} ${request.body.readUtf8()}".trim())
                return when (path) {
                    "/api/cron/jobs" -> lists[minOf(reads++, lists.size - 1)].let { if (it.isEmpty()) json(500, """{"detail":"boom"}""") else json(200, it) }
                    "/api/cron/jobs/task-a/trigger" -> trigger
                    else -> json(404, """{"detail":"Not Found"}""")
                }
            }
        }
        server.start()
        val client = BeaconClient(AuthContext("https://run-again.example.com", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                if (!leaves && request.method == "POST") throw java.net.ConnectException("Synthetic: no route")
                val local = server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
                chain.proceed(request.newBuilder().url(local).build())
            }
        }
        try {
            withTimeoutOrNull(limitMillis) {
                try { ask(NativeSchedules(client)) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: ApiFailure) { "REFUSED ${e.status}" }
                catch (e: java.io.IOException) { "NOT_SENT" }
                catch (e: IllegalStateException) { "NOT_SENT" }
            }
        } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    private val triggers get() = sent.filter { it.startsWith("POST") }
    private val noAnswer get() = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)

    /** What the schedule screens get: the same run behind their "/api/crons/run". */
    private val screen: suspend (NativeSchedules) -> String = {
        it.call("/api/crons/run", emptyMap(), "POST", org.json.JSONObject().put("job_id", "task-a")).toString()
    }

    @Test fun theScreenGetsAnAnswerForNotKnownAndAFailureOnlyForARunThatDidNotHappen() {
        assertEquals("{}", run(json(200, job()), "[${job()}]", ask = screen))
        assertEquals("""{"beacon_run_not_known":true}""", run(noAnswer, "[${job()}]", "", ask = screen))
        assertEquals("REFUSED 409", run(busy, "[${job()}]", ask = screen))
        assertEquals("REFUSED 404", run(json(200, job()), "[]", ask = screen))
    }

    @Test fun theRefreshedJobMeansItStarted() {
        assertEquals("STARTED", run(json(200, job(lastRun = "2026-12-23T09:00:00+04:00")), "[${job()}]"))
        assertEquals(listOf("GET /api/cron/jobs?profile=default", "POST /api/cron/jobs/task-a/trigger?profile=default {}"), sent.toList())
    }

    @Test fun aOneShotThatUsedItsLastRunAlsoStarted() {
        assertEquals("STARTED", run(json(200, job(state = "completed", enabled = false)), "[${job()}]"))
    }

    @Test fun aJobHermesNoLongerFindsIsGone() {
        assertEquals("GONE", run(json(404, """{"detail":"Job not found"}"""), "[${job()}]"))
        assertEquals(1, triggers.size)
    }

    private val busy get() = json(409, """{"detail":"Job is already running or was claimed by another scheduler"}""")

    @Test fun aJobAlreadyRunningCountsAsStarted() {
        assertEquals("STARTED", run(busy, "[${job(live = runningExecution)}]"))
        assertEquals(1, triggers.size)
    }

    @Test fun aRunHermesRefusedWithNothingRunningIsAFailure() {
        assertEquals("REFUSED 409", run(busy, "[${job()}]"))
        assertEquals(1, triggers.size)
    }

    private val gatewaySilent get() = json(503, """{"detail":"gateway_unavailable: control_socket_no_answer"}""")

    @Test fun aGatewayThatDidNotAnswerLeavesItToTheJobList() {
        assertEquals("STARTED", run(gatewaySilent, "[${job()}]", "[${job(live = runningExecution)}]"))
        assertEquals("NOT_KNOWN", run(gatewaySilent, "[${job()}]"))
        assertEquals("NOT_KNOWN", run(json(504, "<html>Gateway Timeout</html>"), "[${job()}]"))
        assertEquals("NOT_KNOWN", run(json(502, "<html>Bad Gateway</html>"), "[${job()}]", ""))
    }

    @Test fun aGatewayThatRanNothingIsARefusal() {
        assertEquals("REFUSED 503", run(json(503, """{"detail":"gateway_unavailable: gateway_stopped:not_ready"}"""), "[${job()}]"))
        assertEquals("REFUSED 500", run(json(500, """{"detail":"boom"}"""), "[${job()}]"))
    }

    @Test fun aJobStillRunningWhenTheWaitEndsStarted() {
        assertEquals("STARTED", run(noAnswer, "[${job()}]", "[${job(live = runningExecution)}]", answerMillis = 500))
        assertEquals(1, triggers.size)
    }

    @Test fun aRunThatFinishedWithoutAnAnswerStarted() {
        assertEquals("STARTED", run(noAnswer, "[${job()}]", "[${job(lastRun = "2026-12-23T09:00:00+04:00")}]", answerMillis = 500))
    }

    @Test fun aSentRunThatShowsNoRunIsNotKnown() {
        assertEquals("NOT_KNOWN", run(noAnswer, "[${job()}]", answerMillis = 500))
    }

    @Test fun aSentRunFollowedByAnUnreadableListIsNotKnown() {
        assertEquals("NOT_KNOWN", run(noAnswer, "[${job()}]", "", answerMillis = 500))
        assertEquals("NOT_KNOWN", run(busy, "[${job()}]", ""))
    }

    @Test fun theCallerHearsThatTheRequestLeftBeforeItsOwnTimeEnds() {
        var left = false
        assertNull(run(noAnswer, "[${job()}]", onSent = { left = true }, limitMillis = 1_500))
        assertTrue(left)
    }

    @Test fun aRequestThatNeverLeftIsAFailure() {
        var left = false
        assertEquals("NOT_SENT", run(noAnswer, "[${job()}]", leaves = false, onSent = { left = true }))
        assertFalse(left)
        assertEquals(emptyList<String>(), triggers)
    }

    @Test fun aJobOutOfTheListOrALapsedSignInSendsNoRun() {
        assertEquals("GONE", run(json(200, job()), "[]"))
        assertEquals("NOT_SENT", run(json(200, job()), "[${job()}]", allowed = false))
        assertEquals(emptyList<String>(), triggers)
    }
}
