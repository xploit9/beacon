package dev.hermes.android.data

import dev.hermes.android.LearningNote
import dev.hermes.android.core.sha256
import dev.hermes.android.core.json
import dev.hermes.android.serverLogQuery
import dev.hermes.android.ui.LearningGraphSettleNanos
import dev.hermes.android.ui.chatLearningGraph
import dev.hermes.android.ui.checkpointLabelKey
import dev.hermes.android.ui.executeNativeServerAction
import dev.hermes.android.ui.learningFrameProgress
import dev.hermes.android.ui.learningNoteHasNode
import dev.hermes.android.ui.learningNoteMatchesNode
import dev.hermes.android.ui.logHourIndex
import dev.hermes.android.ui.ServerActionPollMax
import dev.hermes.android.ui.ServerActionRestartPollMax
import dev.hermes.android.ui.serverActionPollMax
import dev.hermes.android.ui.serverActionStatus
import dev.hermes.android.ui.serverGatewayNeedsRestart
import dev.hermes.android.ui.serverLogLevelFilters
import dev.hermes.android.ui.unavailableOnHermes
import dev.hermes.android.ui.usableRead
import dev.hermes.android.ui.visibleLogLines
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class SettingsTrustB3Test {
    private fun lines(vararg values: String): List<String> = values.toList()
    private fun linesJson(vararg values: String): JSONArray = JSONArray().apply { values.forEach { put(it) } }

    private fun module(): File = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File)
        .firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) { "Run from the Beacon repository or app module" }

    private fun source(relative: String): String = File(module(), relative).readText().replace("\r\n", "\n")

    /** Without [plugin] the version route answers 404, as with a Hermes that has no Beacon plugin of this age. */
    private fun actionClient(plugin: Boolean = false, reply: (Request) -> Pair<Int, JSONObject>): BeaconClient =
        BeaconClient(AuthContext("https://ops.synthetic.example", emptyList(), owner = "owner", nativeProvider = "basic"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val (code, body) = if (!plugin && request.url.encodedPath == "/api/plugins/beacon/mobile/plugin/version") 404 to JSONObject() else reply(request)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }

    @Test(timeout = 30_000) fun aPluginThatCanTellWhenHermesIsBackRestartsItEveryTime() = runBlocking {
        val posts = mutableListOf<String>()
        var shown = "default"
        var job = false
        var call = false
        var missing = false
        var pid = 70
        val client = actionClient(plugin = true) { request ->
            val path = request.url.encodedPath
            val body = okio.Buffer().also { request.body?.writeTo(it) }.readUtf8()
            if (request.method == "POST") posts += (if ("/plugins/" in path) "plugin $body" else "hermes $body")
            when (path) {
                "/api/plugins/beacon/mobile/plugin/version" -> 200 to json("running" to "1.2.11", "installed" to "1.2.11", "restart_profile" to shown)
                "/api/plugins/beacon/admin/plugin/restart" -> when {
                    missing -> 404 to json("detail" to "Not Found")
                    call -> 409 to json("detail" to "End your call before restarting Hermes")
                    job && !body.contains("force") -> 200 to json("restart_started" to false, "restart_error_code" to "cron_running")
                    else -> 200 to json("restart_started" to true, "restart_pid" to ++pid)
                }
                "/api/plugins/beacon/admin/plugin/restart/status" -> 200 to json("pid" to pid, "completed" to true)
                "/api/status" -> 200 to json("gateway_running" to true, "gateway_state" to "running")
                "/api/gateway/restart" -> 200 to json("ok" to true, "pid" to 9, "name" to "gateway-restart")
                "/api/actions/gateway-restart/status" -> 200 to json("name" to "gateway-restart", "pid" to 9, "running" to false, "exit_code" to 0, "lines" to linesJson())
                else -> 404 to json("detail" to "Not Found")
            }
        }
        suspend fun restart(force: Boolean = false) = executeNativeServerAction(client, "/api/gateway/restart", force = force) { }

        repeat(2) { assertEquals("Done", serverActionStatus(restart())) }
        assertEquals(listOf("plugin {}", "plugin {}"), posts)

        job = true
        posts.clear()
        val held = restart()
        assertTrue(held.scheduledJob)
        assertFalse(held.succeeded)
        assertEquals("", serverActionStatus(held))
        assertEquals("Hermes is busy. Restarting stops what it's doing.", gatewayRestartNotice(held))
        assertTrue("the same ask, forced, goes past it", restart(force = true).succeeded)
        assertEquals(listOf("plugin {}", "plugin {\"force\":true}"), posts)

        job = false
        call = true
        posts.clear()
        val during = restart()
        assertFalse(during.succeeded || during.scheduledJob)
        assertEquals("Finish the call or answer the request first.", gatewayRestartNotice(during))
        assertEquals("a call is no missing route: Hermes' own is not asked", listOf("plugin {}"), posts)

        call = false
        missing = true
        posts.clear()
        assertTrue(restart().succeeded)
        assertEquals("a plugin route that answers nothing: Hermes' own, once", listOf("plugin {}", "hermes {}"), posts)
        missing = false
        shown = "work" // the plugin's route restarts another profile's gateway than the one shown
        posts.clear()
        assertTrue(restart().succeeded)
        assertEquals(listOf("hermes {}"), posts)
    }

    @Test fun row125HealthActionsCarryReceiptsAndAttributeOnlyTheirOwnRun() {
        val started = parseServerActionStart(json(
            "ok" to true, "pid" to 42, "name" to "doctor", "archive" to "/home/owner/backups/synthetic.zip",
        ))
        assertEquals("doctor", started.name)
        assertEquals(42, started.pid)
        assertTrue(started.busy)
        assertTrue(started.running)

        val runningLines = linesJson("=== doctor started 09:00 ===", "earlier profile output", "another profile between taps",
            "=== doctor started 10:00 ===", "Checking state.db", "Checking config")
        val running = parseServerActionStatus(started, json(
            "name" to "doctor", "pid" to 42, "running" to true, "exit_code" to JSONObject.NULL,
            "lines" to runningLines,
        ))
        assertTrue(running.busy)
        assertFalse(running.logsOnly)
        assertEquals(listOf("Checking state.db", "Checking config"), running.lines)

        val finished = parseServerActionStatus(running, json(
            "name" to "doctor", "pid" to 42, "running" to false, "exit_code" to 0,
            "lines" to runningLines.apply { put("All checks passed") },
        ))
        assertFalse(finished.busy)
        assertEquals(0, finished.exitCode)
        assertTrue(finished.succeeded)
        assertEquals(listOf("Checking state.db", "Checking config", "All checks passed"), finished.lines)
        assertEquals("Done", serverActionStatus(finished))

        assertEquals("Hermes couldn't do that. Try again.",
            parseServerActionStart(json("ok" to false, "name" to "security-audit", "message" to "Ignored")).error)
        assertFalse(parseServerActionStart(json("ok" to true, "pid" to 9, "name" to "fix")).accepted)

        val wrongName = parseServerActionStatus(started, json("name" to "backup", "pid" to 42, "running" to false, "lines" to runningLines))
        assertFalse(wrongName.busy)
        assertTrue(wrongName.logsOnly)
        assertTrue(wrongName.lines.isEmpty())
        assertEquals("Hermes couldn't do that. Try again.", wrongName.error)

        val foreignRunning = parseServerActionStatus(started, json("name" to "doctor", "pid" to 77, "running" to true, "lines" to runningLines))
        assertTrue(foreignRunning.alreadyRunning)
        assertFalse(foreignRunning.busy)
        assertFalse(foreignRunning.running)
        assertTrue(foreignRunning.lines.isEmpty())
        assertEquals("Already running", serverActionStatus(foreignRunning))

        val foreignFinished = parseServerActionStatus(started, json("name" to "doctor", "pid" to 77, "running" to false, "exit_code" to 0, "lines" to runningLines))
        assertTrue(foreignFinished.logsOnly)
        assertFalse(foreignFinished.alreadyRunning)
        assertTrue(foreignFinished.lines.isEmpty())
        assertEquals("Hermes couldn't do that. Try again.", foreignFinished.error)
        assertEquals("Failed", serverActionStatus(foreignFinished))

        val unattributed = parseServerActionStatus(started, json("name" to "doctor", "pid" to 42, "running" to false, "exit_code" to 0, "lines" to linesJson("Output from an earlier run")))
        assertTrue(unattributed.logsOnly)
        assertTrue(unattributed.lines.isEmpty())
        assertEquals(0, unattributed.exitCode)
        assertEquals("Done", serverActionStatus(unattributed))

        val outgrown = parseServerActionStatus(started, json("name" to "doctor", "pid" to 42, "running" to true,
            "lines" to linesJson(*(0 until ServerActionStatusLines + 50).map { "line $it" }.toTypedArray())))
        assertTrue("a run past the 500-line tail falls back to logs", outgrown.logsOnly)
        assertTrue(outgrown.lines.isEmpty())

        assertEquals(listOf("new line"), actionLogLines("doctor", listOf("=== doctor started 09:00 ===", "old line", "=== doctor started 10:00 ===", "new line")))
        assertEquals(emptyList<String>(), actionLogLines("doctor", listOf("old", "=== doctor started 10:00 ===")))
        assertNull(actionLogLines("backup", listOf("=== doctor started 10:00 ===", "new line")))

        assertEquals("doctor", serverActionNameForPath("/api/ops/doctor"))
        assertEquals("security-audit", serverActionNameForPath("/api/ops/security-audit"))
        assertEquals("checkpoints-prune", serverActionNameForPath("/api/ops/checkpoints/prune"))
        assertEquals("backup", serverActionNameForPath("/api/ops/backup"))
        assertEquals("gateway-restart", serverActionNameForPath("/api/gateway/restart"))
    }

    @Test fun serverActionsKeepTimeoutAndMissingRouteCoverage() {
        val started = parseServerActionStart(json("ok" to true, "pid" to 7, "name" to "doctor"))
        val timeout = serverActionAfterTimeout(started)
        assertFalse(timeout.busy)
        assertFalse(timeout.running)
        assertTrue(timeout.timedOut)
        assertEquals("Hermes took too long", timeout.error)
        assertEquals("Failed", serverActionStatus(timeout))

        val missing = serverActionFailureText(ApiFailure(404, "missing"))
        val serverError = ApiFailure(500, "server failed")
        assertEquals("Not available on this Hermes", missing)
        assertEquals(appErrorText(serverError), serverActionFailureText(serverError))
        assertNotEquals("Not available on this Hermes", serverActionFailureText(serverError))
    }

    @Test fun restartGetsTwoMinutesAndItsTimeoutSaysDidntComeBack() {
        assertEquals(120, ServerActionRestartPollMax)
        assertEquals(600, ServerActionPollMax)
        assertEquals(120, serverActionPollMax(GATEWAY_RESTART_ACTION))
        assertEquals(600, serverActionPollMax(DOCTOR_ACTION))
        assertEquals(600, serverActionPollMax(SECURITY_AUDIT_ACTION))
        assertEquals(600, serverActionPollMax(BACKUP_ACTION))

        val started = parseServerActionStart(json("ok" to true, "pid" to 9, "name" to "gateway-restart"))
        val timeout = serverActionAfterTimeout(started)
        assertFalse(timeout.busy)
        assertFalse(timeout.running)
        assertTrue(timeout.timedOut)
        assertEquals("Didn't come back", timeout.error)
        assertEquals("Didn't come back", serverActionStatus(timeout, "Restarting…"))
    }

    @Test(timeout = 15_000) fun gatewayRestartPollingStopsAtTwoMinutes() = runTest {
        var posts = 0
        var statusReads = 0
        val client = actionClient { request ->
            when {
                request.method == "POST" && request.url.encodedPath == "/api/gateway/restart" -> {
                    posts++
                    200 to json("ok" to true, "pid" to 9, "name" to "gateway-restart")
                }
                request.method == "GET" && request.url.encodedPath == "/api/actions/gateway-restart/status" -> {
                    statusReads++
                    if (statusReads == 1) 200 to json("name" to "gateway-restart", "pid" to 0, "running" to false, "lines" to linesJson())
                    else 200 to json("name" to "gateway-restart", "pid" to 9, "running" to true,
                        "lines" to linesJson("=== gateway-restart started 10:00 ===", "Restarting gateway..."))
                }
                else -> error("Unexpected synthetic request ${request.method} ${request.url}")
            }
        }
        val result = executeNativeServerAction(client, "/api/gateway/restart") {}
        assertEquals(1, posts)
        assertEquals(1 + ServerActionRestartPollMax, statusReads)
        assertEquals(120_000L, testScheduler.currentTime)
        assertTrue(result.timedOut)
        assertEquals("Didn't come back", result.error)
        assertEquals("Didn't come back", serverActionStatus(result))
    }

    @Test fun executedActionRecordsTheTapBaselineAndShowsOnlyItsOwnLines() = runBlocking {
        var statusReads = 0
        var posts = 0
        val requestedLines = mutableListOf<String>()
        val old = linesJson("=== doctor started 09:00 ===", "earlier profile output")
        val client = actionClient { request ->
            when {
                request.url.encodedPath == "/api/actions/doctor/status" -> {
                    statusReads++
                    requestedLines += request.url.queryParameter("lines").orEmpty()
                    if (statusReads == 1) 200 to json("name" to "doctor", "pid" to 9, "running" to false, "exit_code" to 0, "lines" to old)
                    else 200 to json("name" to "doctor", "pid" to 42, "running" to false, "exit_code" to 0,
                        "lines" to linesJson("=== doctor started 09:00 ===", "earlier profile output", "another profile between taps", "=== doctor started 10:00 ===", "Own check output"))
                }
                request.method == "POST" && request.url.encodedPath == "/api/ops/doctor" -> {
                    posts++
                    200 to json("ok" to true, "pid" to 42, "name" to "doctor")
                }
                else -> error("Unexpected synthetic request ${request.method} ${request.url}")
            }
        }
        val published = mutableListOf<NativeServerActionRun>()
        val result = executeNativeServerAction(client, "/api/ops/doctor") { published += it }
        assertEquals(1, posts)
        assertEquals(2, statusReads)
        assertEquals(listOf("1", "500"), requestedLines)
        assertEquals(listOf("Own check output"), result.lines)
        assertEquals(0, result.exitCode)
        assertTrue(result.succeeded)
        assertEquals("Done", serverActionStatus(result))
    }

    @Test fun executedActionAlreadyRunningSkipsPostingAndAttributesNothing() = runBlocking {
        var statusReads = 0
        var posts = 0
        val client = actionClient { request ->
            when {
                request.url.encodedPath == "/api/actions/doctor/status" -> {
                    statusReads++
                    200 to json("name" to "doctor", "pid" to 9, "running" to true, "lines" to linesJson("Earlier output"))
                }
                request.method == "POST" -> { posts++; 200 to json("ok" to true, "pid" to 42, "name" to "doctor") }
                else -> error("Unexpected synthetic request ${request.method} ${request.url}")
            }
        }
        val published = mutableListOf<NativeServerActionRun>()
        val result = executeNativeServerAction(client, "/api/ops/doctor") { published += it }
        assertTrue(result.alreadyRunning)
        assertEquals("Already running", serverActionStatus(result))
        assertTrue(result.lines.isEmpty())
        assertEquals(0, posts)
        assertEquals(1, statusReads)
        assertTrue(published.any { it.alreadyRunning })
    }

    @Test fun executedActionWithoutTapBaselineShowsDoneAndLogsOnly() = runBlocking {
        var statusReads = 0
        var posts = 0
        val client = actionClient { request ->
            when {
                request.url.encodedPath == "/api/actions/doctor/status" -> {
                    statusReads++
                    if (statusReads == 1) 404 to json("detail" to "missing")
                    else 200 to json("name" to "doctor", "pid" to 42, "running" to false, "exit_code" to 0,
                        "lines" to linesJson("Earlier output", "More earlier output"))
                }
                request.method == "POST" -> { posts++; 200 to json("ok" to true, "pid" to 42, "name" to "doctor") }
                else -> error("Unexpected synthetic request ${request.method} ${request.url}")
            }
        }
        val result = executeNativeServerAction(client, "/api/ops/doctor") { }
        assertEquals(1, posts)
        assertEquals(2, statusReads)
        assertTrue(result.logsOnly)
        assertTrue(result.lines.isEmpty())
        assertEquals(0, result.exitCode)
        assertEquals("Done", serverActionStatus(result))
    }

    @Test(timeout = 15_000) fun executedGatewayRestartPollsStatusUntilDoneAndARefusalFails() = runTest {
        var posts = 0
        var statusReads = 0
        val old = listOf("=== gateway-restart started 09:59 ===", "Old restart output")
        val own = listOf("=== gateway-restart started 10:00 ===", "Restarting gateway...")
        val done = own + "Gateway restart completed."
        val client = actionClient { request ->
            when {
                request.url.encodedPath == "/api/gateway/restart" && request.method == "POST" -> {
                    posts++
                    200 to json("ok" to true, "pid" to 9, "name" to "gateway-restart")
                }
                request.url.encodedPath == "/api/actions/gateway-restart/status" -> {
                    statusReads++
                    when (statusReads) {
                        1 -> 200 to json("name" to "gateway-restart", "pid" to 9, "running" to false, "lines" to linesJson(*old.toTypedArray()))
                        2 -> 200 to json("name" to "gateway-restart", "pid" to 9, "running" to true, "lines" to linesJson(*(old + own).toTypedArray()))
                        else -> 200 to json("name" to "gateway-restart", "pid" to 9, "running" to false, "exit_code" to 0, "lines" to linesJson(*done.toTypedArray()))
                    }
                }
                else -> error("Unexpected synthetic request ${request.method} ${request.url}")
            }
        }
        val published = mutableListOf<NativeServerActionRun>()
        val result = executeNativeServerAction(client, "/api/gateway/restart") { published += it }
        assertEquals(1, posts)
        assertEquals(3, statusReads)
        assertTrue(result.succeeded)
        assertEquals("Done", serverActionStatus(result))
        assertEquals(listOf("Restarting gateway...", "Gateway restart completed."), result.lines)
        assertTrue("polling publishes the running state", published.any { it.running })

        var refusalPosts = 0
        var refusalReads = 0
        val refusing = actionClient { request ->
            when {
                request.method == "POST" && request.url.encodedPath == "/api/gateway/restart" -> {
                    refusalPosts++
                    200 to json("ok" to true, "pid" to 10, "name" to "gateway-restart")
                }
                request.url.encodedPath == "/api/actions/gateway-restart/status" -> {
                    refusalReads++
                    when (refusalReads) {
                        1 -> 200 to json("name" to "gateway-restart", "pid" to 10, "running" to false, "lines" to linesJson())
                        2 -> 200 to json("name" to "gateway-restart", "pid" to 10, "running" to true, "lines" to linesJson("=== gateway-restart started 10:01 ==="))
                        else -> 200 to json("name" to "gateway-restart", "pid" to 10, "running" to false, "exit_code" to 1,
                            "lines" to linesJson("=== gateway-restart started 10:01 ===", "Refusing to restart a multiplexed gateway without --force"))
                    }
                }
                else -> error("Unexpected synthetic request ${request.method} ${request.url}")
            }
        }
        val refused = executeNativeServerAction(refusing, "/api/gateway/restart") { }
        assertEquals(1, refusalPosts)
        assertEquals(3, refusalReads)
        assertFalse(refused.succeeded)
        assertEquals("Failed", serverActionStatus(refused))
        assertEquals(listOf("Refusing to restart a multiplexed gateway without --force"), refused.lines)

        val spawnRefused = executeNativeServerAction(actionClient { request ->
            when {
                request.url.encodedPath == "/api/actions/gateway-restart/status" -> 404 to json("detail" to "missing")
                request.method == "POST" -> 500 to json("detail" to "Failed to restart gateway")
                else -> error("Unexpected synthetic request ${request.method} ${request.url}")
            }
        }, "/api/gateway/restart") { }
        assertFalse(spawnRefused.succeeded)
        assertTrue(spawnRefused.error.isNotBlank())
        assertEquals("Failed", serverActionStatus(spawnRefused))
    }

    @Test fun row125SixtyLineBurstBetweenPollsShowsOnlyTheRunsLast24Lines() = runBlocking {
        var posts = 0
        var statusReads = 0
        val requestedLines = mutableListOf<String>()
        val old = (1..20).map { "old run line $it" }
        val header = "=== doctor started 10:00 ==="
        fun statusTail(body: List<String>): JSONArray = linesJson(*body.toTypedArray())
        val client = actionClient { request ->
            when {
                request.url.encodedPath == "/api/actions/doctor/status" -> {
                    statusReads++
                    requestedLines += request.url.queryParameter("lines").orEmpty()
                    when (statusReads) {
                        1 -> 200 to json("name" to "doctor", "pid" to 41, "running" to false, "lines" to statusTail(old + listOf("=== doctor started 09:00 ===", "old output")))
                        2 -> 200 to json("name" to "doctor", "pid" to 42, "running" to true, "lines" to statusTail(old + header + listOf("Checking state.db", "Checking config")))
                        else -> 200 to json("name" to "doctor", "pid" to 42, "running" to false, "exit_code" to 0,
                            "lines" to statusTail(old + header + (1..63).map { "burst line $it" }))
                    }
                }
                request.method == "POST" && request.url.encodedPath == "/api/ops/doctor" -> {
                    posts++
                    200 to json("ok" to true, "pid" to 42, "name" to "doctor")
                }
                else -> error("Unexpected synthetic request ${request.method} ${request.url}")
            }
        }
        val result = executeNativeServerAction(client, "/api/ops/doctor") { }
        assertEquals(1, posts)
        assertEquals(3, statusReads)
        assertEquals("1", requestedLines.first())
        assertTrue("every poll asks for the wide tail", requestedLines.drop(1).all { it == "500" })
        assertFalse(result.logsOnly)
        assertEquals((40..63).map { "burst line $it" }, result.lines.takeLast(ServerActionOutputLines))
        assertEquals(24, ServerActionOutputLines)
        assertTrue(result.lines.none { it.startsWith("old run line") || it.startsWith("=== doctor started 09:00") })
    }

    @Test fun row125GatewayRestartIsOfferedOnlyWhenDownOrNotAnswering() {
        fun state(overall: String = "degraded", gateway: String = "running", gatewayRunning: Boolean? = true,
            status: String = "ok", detail: String = "running", storageStatus: String = "ok", storageDetail: String = "",
            asked: Boolean = true, loading: Boolean = false, error: String = "", stale: Int = -1) = NativeServerState(
            asked = asked, loading = loading, error = error, overall = overall, gatewayState = gateway,
            gatewayRunning = gatewayRunning, beatStale = stale,
            components = listOf(NativeComponent("gateway", status, detail), NativeComponent("storage", storageStatus, storageDetail)),
        )
        assertFalse("a healthy gateway stays untouched", serverGatewayNeedsRestart(state(overall = "ok")))
        assertFalse("another degraded component is not a gateway failure", serverGatewayNeedsRestart(state(storageStatus = "error", storageDetail = "disk")))
        assertFalse("starting is not down", serverGatewayNeedsRestart(state(gateway = "starting", status = "degraded", detail = "starting")))
        assertFalse("nothing loaded is not an answer", serverGatewayNeedsRestart(state(gatewayRunning = false, gateway = "stopped", status = "degraded", detail = "stopped", asked = false)))
        assertFalse("refreshing hides the offer", serverGatewayNeedsRestart(state(gatewayRunning = false, gateway = "stopped", status = "degraded", detail = "stopped", loading = true)))
        assertFalse("a failed Health read hides the offer", serverGatewayNeedsRestart(state(gatewayRunning = false, gateway = "stopped", status = "degraded", detail = "stopped", error = "Unavailable")))
        assertTrue("Hermes reports the gateway is not running", serverGatewayNeedsRestart(state(gatewayRunning = false, gateway = "stopped", status = "degraded", detail = "stopped")))
        assertTrue("a startup failure is down", serverGatewayNeedsRestart(state(gatewayRunning = false, gateway = "startup_failed", status = "degraded", detail = "startup_failed")))
        assertTrue("a retained watchdog failure is down", serverGatewayNeedsRestart(state(gatewayRunning = false, gateway = "degraded", status = "degraded", detail = "degraded")))
        assertTrue("a silent heartbeat is not answering", serverGatewayNeedsRestart(state(overall = "degraded", gateway = "running", stale = 121)))

        val hermesDown = parseServerStatus(json(
            "gateway_running" to false, "gateway_state" to "startup_failed", "overall" to "degraded",
            "components" to JSONObject().put("gateway", json("status" to "degraded", "state" to "startup_failed")),
        )).copy(asked = true)
        assertEquals(false, hermesDown.gatewayRunning)
        assertTrue(serverGatewayNeedsRestart(hermesDown))
        val hermesUp = parseServerStatus(json(
            "gateway_running" to true, "gateway_state" to "running", "overall" to "degraded",
            "components" to JSONObject().put("gateway", json("status" to "ok", "state" to "running"))
                .put("storage", json("status" to "degraded")),
        )).copy(asked = true)
        assertEquals(true, hermesUp.gatewayRunning)
        assertFalse("another degraded component does not restart a running gateway", serverGatewayNeedsRestart(hermesUp))
    }

    @Test fun row127LogsHourTracebacksServerLevelQueryAndFollowRows() {
        val now = Instant.parse("2026-12-17T12:20:00Z").toEpochMilli()
        val zone = ZoneOffset.UTC
        val info = "2026-12-17 12:01:00,000 INFO gateway: ready"
        val warning = "2026-12-17 12:02:00,000 WARNING gateway: slow poll"
        val traceback = "  File \"poll.py\", line 8, in run"
        val error = "2026-12-17 12:03:00,000 ERROR gateway: write failed"
        val old = "2026-12-17 11:59:00,000 ERROR gateway: old failure"
        val all = listOf(info, warning, traceback, error, old)
        val hour = logHourIndex(parseServerLogLine(warning)!!, now, zone)

        assertEquals(listOf("", "INFO", "WARNING", "ERROR"), serverLogLevelFilters)
        assertEquals(listOf(info, warning, traceback, error), visibleLogLines(all, hour, now, zone))
        assertEquals(all, visibleLogLines(all, -1, now, zone))
        val warningQuery = serverLogQuery("errors", "", "WARNING")
        assertEquals("errors", warningQuery["file"])
        assertEquals("100", warningQuery["lines"])
        assertEquals("WARNING", warningQuery["level"])
        assertFalse(serverLogQuery("errors", "", "").containsKey("level"))
        assertFalse(serverLogQuery("errors", "timeout", "").containsKey("level"))
    }

    @Test fun row128UsageBarsAndTopModelsFollowTheRealAnalyticsShapes() {
        val usage = parseUsageAnalytics(json(
            "daily" to JSONArray()
                .put(json("day" to "2026-12-15", "input_tokens" to 100, "output_tokens" to 25, "api_calls" to 2))
                .put(json("day" to "2026-12-16", "input_tokens" to 8, "output_tokens" to 2, "api_calls" to 1)),
            "totals" to json("total_input" to 108, "total_output" to 27, "total_sessions" to 3, "total_api_calls" to 3),
        ))
        val series = usageSeries(usage.daily, 7, LocalDate.of(2026, 12, 17))
        assertEquals(7, series.size)
        assertEquals("2026-12-11", series.first().day)
        assertEquals(125L, series.first { it.day == "2026-12-15" }.tokens)
        assertEquals("an idle day today is drawn as one", listOf("2026-12-16" to 10L, "2026-12-17" to 0L), series.takeLast(2).map { it.day to it.tokens })
        assertEquals(135L, usage.tokens)

        val empty = usageSeries(emptyList(), 7, LocalDate.of(2026, 12, 17))
        assertEquals("2026-12-11", empty.first().day)
        assertEquals("2026-12-17", empty.last().day)
        assertTrue(empty.all { it.tokens == 0L })

        val shifted = usageSeries(listOf(
            NativeUsageDay("2026-12-01", 3),
            NativeUsageDay("2026-12-18", 7),
        ), 2, LocalDate.of(2026, 12, 17))
        assertEquals(listOf("2026-12-01", "2026-12-17", "2026-12-18"), shifted.map { it.day })
        assertEquals(0L, shifted.first { it.day == "2026-12-17" }.tokens)
        assertEquals(7L, shifted.last().tokens)

        val models = parseUsageModels(json("models" to JSONArray()
            .put(json("model" to "small-model", "provider" to "p1", "input_tokens" to 10, "output_tokens" to 5, "sessions" to 2))
            .put(json("model" to "large-model", "provider" to "p2", "input_tokens" to 40, "output_tokens" to 20, "sessions" to 5))
            .put(json("model" to "middle-model", "provider" to "p3", "input_tokens" to 15, "output_tokens" to 10, "sessions" to 3))))
        assertEquals(listOf("large-model", "middle-model", "small-model"), models.map { it.model })
        assertEquals(60L, models.first().tokens)
        assertEquals(0.5f, usageBarFraction(50, 100), 0.0001f)
        assertEquals(0f, usageBarFraction(0, 100), 0.0001f)

        try {
            parseUsageAnalytics(json("daily" to JSONArray()))
            throw AssertionError("Hermes always sends totals; the parser must not invent a fallback")
        } catch (_: JSONException) { }
    }

    @Test fun row133BackupsUseHermesReceiptsPlainLabelsAndTheUserDocumentPicker() {
        val started = parseServerActionStart(json(
            "ok" to true, "pid" to 7, "name" to "backup",
            "archive" to "/home/owner/.hermes/backups/hermes-backup-20261217.zip",
        ))
        assertEquals("hermes-backup-20261217.zip", backupArchiveName(started.archive))
        assertEquals("hermes-backup.zip", backupArchiveName(" "))
        assertEquals("Saved file versions", checkpointLabelKey("store"))
        assertEquals("Older versions", checkpointLabelKey("legacy-20261201-synthetic"))
        assertEquals("Older versions", checkpointLabelKey("unknown-internal-folder"))
    }

    @Test fun row423RecapCountsSessionsAndTokensAndDismissesPerMonth() {
        val usage = json("totals" to json("total_input" to 1200L, "total_output" to 300L, "total_sessions" to 4L, "total_api_calls" to 9L))
        val recap = parseHermesRecap(usage)!!
        assertEquals(4, recap.sessions)
        assertEquals(1500L, recap.tokens)
        assertNull(parseHermesRecap(json("daily" to JSONArray())))

        val december = recapMonthKey(Instant.parse("2026-12-17T12:00:00Z").toEpochMilli(), ZoneOffset.UTC)
        val january = recapMonthKey(Instant.parse("2027-01-01T00:00:01Z").toEpochMilli(), ZoneOffset.UTC)
        assertEquals("2026-12", december)
        assertEquals("2027-01", january)
        assertFalse(recapShouldShow(recap, december, december))
        assertTrue(recapShouldShow(recap, january, december))
        assertFalse(recapShouldShow(null, january, ""))
    }

    @Test fun row422PerChatLearningShowsOnlyItsOwnItems() {
        val now = Instant.parse("2026-12-17T12:00:00Z").toEpochMilli()
        fun fingerprint(text: String) = sha256(text.trim().toByteArray()).take(12)
        val longTitle = "L".repeat(90)
        val longLabel = "L".repeat(80) + "…"
        val remember = "Remember calls\nwith context"
        val user = "Prefers plain words"
        val heading = "## Heading note\nwith context"
        val rememberId = "memory:memory:0:" + fingerprint(remember)
        val profileId = "memory:profile:0:" + fingerprint(user)
        val headingId = "memory:memory:2:" + fingerprint(heading)
        val longId = "memory:memory:3:" + fingerprint(longTitle)
        val graph = parseLearningGraph(json(
            "nodes" to JSONArray()
                .put(json("id" to "deploy", "label" to "deploy", "kind" to "skill", "category" to "ops", "useCount" to 3))
                .put(json("id" to "other", "label" to "other", "kind" to "skill", "category" to "ops", "use_count" to 9))
                .put(json("id" to rememberId, "label" to "Remember calls", "kind" to "memory", "category" to "memory", "memorySource" to "memory", "useCount" to 0))
                .put(json("id" to profileId, "label" to user, "kind" to "memory", "category" to "profile", "memorySource" to "profile", "useCount" to 0))
                .put(json("id" to "memory:memory:1:secret", "label" to "Other chat secret", "kind" to "memory", "category" to "memory", "memorySource" to "memory", "useCount" to 0))
                .put(json("id" to headingId, "label" to "Heading note", "kind" to "memory", "category" to "memory", "memorySource" to "memory", "useCount" to 0))
                .put(json("id" to longId, "label" to longLabel, "kind" to "memory", "category" to "memory", "memorySource" to "memory", "useCount" to 0))
                .put(json("id" to "memory:other:4:x", "label" to "Remember calls", "kind" to "memory", "category" to "other", "useCount" to 0))
                .put(json("label" to "Missing id", "kind" to "skill")),
            "edges" to JSONArray()
                .put(json("source" to "deploy", "target" to rememberId))
                .put(json("source" to "deploy", "target" to "memory:memory:1:secret"))
                .put(json("source" to "other", "target" to profileId))
                .put(json("source" to "deploy", "target" to "deploy")),
        ))
        assertEquals(8, graph.nodes.size)
        assertEquals(3, graph.edges.size)
        assertEquals(0, graph.nodes.first { it.id == "other" }.useCount)
        assertEquals("memory", graph.nodes.first { it.id == rememberId }.memorySource)
        assertEquals("profile", graph.nodes.first { it.id == profileId }.memorySource)

        val notes = listOf(
            LearningNote("n1", "Skill updated", now, "skill", json("action" to "patch", "name" to "deploy")),
            LearningNote("n2", "Memory updated", now, "memory", json("target" to "memory", "content" to remember)),
            LearningNote("n3", "Memory updated", now, "memory", json("target" to "user", "content" to user)),
            LearningNote("n4", "Memory updated", now, "memory", json("target" to "memory", "content" to heading)),
            LearningNote("n5", "Memory updated", now, "memory", json("target" to "memory", "content" to longTitle)),
            LearningNote("n6", "Memory updated", now, "memory", json("target" to "memory", "content" to user)),
            LearningNote("n7", "Memory updated", now, "memory", json("target" to "user", "content" to remember)),
        )
        val chat = chatLearningGraph(graph, notes)
        assertEquals(setOf("deploy", rememberId, profileId, headingId, longId), chat.nodes.map { it.id }.toSet())
        assertEquals("deploy", chat.nodes.first { it.id == "deploy" }.label)
        assertEquals("Remember calls", chat.nodes.first { it.id == rememberId }.label)
        assertEquals(user, chat.nodes.first { it.id == profileId }.label)
        assertEquals("Heading note", chat.nodes.first { it.id == headingId }.label)
        assertEquals(longLabel, chat.nodes.first { it.id == longId }.label)
        assertTrue(chat.nodes.none { it.label == "Other chat secret" })
        assertEquals(listOf(NativeLearningEdge("deploy", rememberId)), chat.edges)
        assertTrue(learningNoteMatchesNode(graph.nodes.first { it.id == "deploy" }, notes[0]))
        assertTrue(learningNoteMatchesNode(graph.nodes.first { it.id == rememberId }, notes[1]))
        assertTrue(learningNoteMatchesNode(graph.nodes.first { it.id == profileId }, notes[2]))
        assertTrue(learningNoteMatchesNode(graph.nodes.first { it.id == headingId }, notes[3]))
        assertTrue(learningNoteMatchesNode(graph.nodes.first { it.id == longId }, notes[4]))
        assertFalse(learningNoteMatchesNode(graph.nodes.first { it.id == profileId }, notes[1]))
        assertFalse(learningNoteMatchesNode(graph.nodes.first { it.id == profileId }, notes[5]))
        assertFalse(learningNoteMatchesNode(graph.nodes.first { it.id == rememberId }, notes[6]))
        assertFalse(learningNoteMatchesNode(graph.nodes.first { it.id == "memory:other:4:x" }, notes[1]))
        assertFalse(learningNoteMatchesNode(graph.nodes.first { it.id == "other" }, notes[0]))

        val start = 1_000_000_000L
        assertEquals(0.25f, learningFrameProgress(start, start + 100_000_000L)!!, 0.0001f)
        assertNull(learningFrameProgress(start, start + LearningGraphSettleNanos))
        assertNull(learningFrameProgress(start, start + LearningGraphSettleNanos + 1L))
    }

    @Test fun row422OpenOnlyForSavedLearnableNotes() {
        val now = Instant.parse("2026-12-17T12:00:00Z").toEpochMilli()
        fun note(id: String, kind: String, detail: JSONObject) = LearningNote(id, "Learned", now, kind, detail)
        assertTrue("saved skill create", learningNoteHasNode(note("s1", "skill", json("action" to "create", "name" to "deploy"))))
        assertTrue("saved skill edit", learningNoteHasNode(note("s2", "skill", json("action" to "patch", "name" to "deploy"))))
        assertFalse("skill removal", learningNoteHasNode(note("s3", "skill", json("action" to "delete", "name" to "old-deploy"))))
        assertFalse("skill without a name", learningNoteHasNode(note("s4", "skill", json("action" to "create", "name" to " "))))
        assertTrue("saved memory note", learningNoteHasNode(note("m1", "memory", json("target" to "memory", "action" to "add", "content" to "Prefers quiet places"))))
        assertTrue("saved user note", learningNoteHasNode(note("m2", "user", json("target" to "user", "content" to "Prefers plain words"))))
        assertFalse("memory remove has no content", learningNoteHasNode(note("m3", "memory", json("target" to "memory", "action" to "remove"))))
        assertFalse("memory patch with old/new text has no content", learningNoteHasNode(note("m4", "memory", json("target" to "memory", "action" to "patch", "old_text" to "a", "new_text" to "b"))))
        assertFalse("staged memory tidy-up is not saved", learningNoteHasNode(note("m5", "memory", json("target" to "memory", "pending_id" to "p1", "action" to "add", "content" to "Staged memory"))))
        assertTrue("an applied memory tidy-up is saved", learningNoteHasNode(note("m6", "memory", json("target" to "memory", "pending_id" to "p2", "action" to "add", "content" to "Applied memory", "decision" to "applied"))))
        assertFalse("a discarded memory tidy-up is not saved", learningNoteHasNode(note("m7", "memory", json("target" to "memory", "pending_id" to "p3", "action" to "add", "content" to "Discarded memory", "decision" to "discarded"))))
        assertFalse("a pending skill change is not saved", learningNoteHasNode(note("s5", "skill", json("action" to "create", "name" to "deploy", "pending_id" to "p4"))))
        assertFalse("a learning line names no graph node", learningNoteHasNode(note("l1", "learning", json("name" to "deploy"))))
        assertFalse("a review line names no graph node", learningNoteHasNode(note("r1", "review", json("content" to "Deploy notes"))))
    }

    @Test fun row422LearningNotesMatchHermesFingerprintsOrNothing() {
        val now = Instant.parse("2026-12-17T12:00:00Z").toEpochMilli()
        fun fingerprint(text: String) = sha256(text.trim().toByteArray()).take(12)
        val alpha = "## Project Atlas\nalpha"
        val beta = "## Project Atlas\nbeta \n"
        val user = "Prefers plain words"
        val fallback = "Remember calls"
        val graph = parseLearningGraph(json(
            "nodes" to JSONArray()
                .put(json("id" to "memory:memory:0:" + fingerprint(alpha), "label" to "Project Atlas", "kind" to "memory", "memorySource" to "memory"))
                .put(json("id" to "memory:memory:1:" + fingerprint(beta), "label" to "Project Atlas", "kind" to "memory", "memorySource" to "memory"))
                .put(json("id" to "memory:profile:0:" + fingerprint(user), "label" to user, "kind" to "memory", "memorySource" to "profile"))
                .put(json("id" to "memory:memory:2:" + fingerprint(fallback), "label" to fallback, "kind" to "memory")),
        ))
        val nodeA = graph.nodes.first { it.id == "memory:memory:0:" + fingerprint(alpha) }
        val nodeB = graph.nodes.first { it.id == "memory:memory:1:" + fingerprint(beta) }
        val profileNode = graph.nodes.first { it.id == "memory:profile:0:" + fingerprint(user) }
        val fallbackNode = graph.nodes.first { it.id == "memory:memory:2:" + fingerprint(fallback) }
        assertEquals("", fallbackNode.memorySource)
        val noteA = LearningNote("n1", "Memory updated", now, "memory", json("target" to "memory", "content" to alpha))
        val noteB = LearningNote("n2", "Memory updated", now, "memory", json("target" to "memory", "content" to beta))
        val userNote = LearningNote("n3", "Memory updated", now, "user", json("target" to "user", "content" to user))
        val fallbackNote = LearningNote("n4", "Memory updated", now, "memory", json("target" to "memory", "content" to fallback))
        val removeNote = LearningNote("n5", "Memory updated", now, "memory", json("target" to "memory", "action" to "remove"))
        assertTrue(learningNoteMatchesNode(nodeA, noteA))
        assertFalse("another body with the same first line never matches", learningNoteMatchesNode(nodeA, noteB))
        assertTrue(learningNoteMatchesNode(nodeB, noteB))
        assertFalse(learningNoteMatchesNode(nodeB, noteA))
        assertTrue("a user note matches the profile node", learningNoteMatchesNode(profileNode, userNote))
        assertFalse(learningNoteMatchesNode(nodeA, userNote))
        assertFalse("the memorySource id fallback is gone", learningNoteMatchesNode(fallbackNode, fallbackNote))
        assertFalse(learningNoteMatchesNode(nodeA, removeNote))
        assertEquals(setOf(nodeA.id, profileNode.id), chatLearningGraph(graph, listOf(noteA, userNote)).nodes.map { it.id }.toSet())
    }

    @Test fun routePolicyOpensOnlyTheNewNativeRoutesWithTheirOwnMethods() {
        val getOnly = listOf(
            "/api/status", "/api/logs", "/api/ops/checkpoints", "/api/analytics/usage", "/api/analytics/models",
            "/api/learning/graph", "/api/ops/backup/download",
            "/api/actions/doctor/status", "/api/actions/security-audit/status",
            "/api/actions/checkpoints-prune/status", "/api/actions/backup/status", "/api/actions/gateway-restart/status",
        )
        for (path in getOnly) {
            assertTrue("GET $path", NativeOperationPolicy.direct(path, "GET"))
            for (method in listOf("POST", "PUT", "PATCH", "DELETE", "HEAD", "get"))
                assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }
        val postOnly = listOf("/api/ops/doctor", "/api/ops/security-audit", "/api/ops/checkpoints/prune", "/api/ops/backup")
        for (path in postOnly) {
            assertTrue("POST $path", NativeOperationPolicy.direct(path, "POST"))
            for (method in listOf("GET", "PUT", "PATCH", "DELETE", "HEAD", "post"))
                assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        }
        for (path in listOf(
            "/api/actions/doctor/status/extra", "/api/actions/doctor",
            "/api/ops/backup/extra", "/api/ops/fix", "/api/learning/graph/extra", "/api/analytics/models/extra",
            "/api/learning/node/extra",
        )) assertFalse(path, NativeOperationPolicy.direct(path, "GET") || NativeOperationPolicy.direct(path, "POST"))
        assertTrue(NativeOperationPolicy.direct("/api/learning/node", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/learning/node", "PUT"))
        assertTrue(NativeOperationPolicy.direct("/api/learning/node", "DELETE"))
        assertFalse(NativeOperationPolicy.direct("/api/learning/node", "POST"))
    }

    @Test fun nativeReadsUseSharedLoadWithHttpStatusAndFreshness() {
        assertTrue(unavailableOnHermes(json("_status" to 404)))
        assertFalse(unavailableOnHermes(json("_status" to 500)))
        assertFalse(unavailableOnHermes(null))
        assertFalse(usableRead(json("_status" to 404, "nodes" to JSONArray()), "nodes"))
        assertTrue(usableRead(json("_error" to "Couldn't refresh", "nodes" to JSONArray()), "nodes"))
        assertFalse(usableRead(json("daily" to JSONArray()), "daily", "totals"))
        assertTrue(usableRead(json("daily" to JSONArray(), "totals" to JSONObject()), "daily", "totals"))

        assertTrue(screenReadCacheable("/api/analytics/usage", mapOf("profile" to "p", "days" to "30"), "p"))
        assertTrue(screenReadCacheable("/api/analytics/models", mapOf("profile" to "p", "days" to "90"), "p"))
        assertTrue(screenReadCacheable("/api/learning/graph", mapOf("profile" to "p"), "p"))
        assertFalse(screenReadCacheable("/api/analytics/usage", mapOf("profile" to "q", "days" to "30"), "p"))
        assertFalse(screenReadCacheable("/api/analytics/usage", mapOf("profile" to "p", "days" to "30", "session_id" to "s"), "p"))
        assertFalse(screenReadCacheable("/api/learning/node", mapOf("profile" to "p"), "p"))
    }

    /** 158 (Must 4): the doctor restarts the gateway it just checked, so it names no profile; Health keeps naming its own. */
    @Test fun theDoctorRestartsWithoutAProfileAndHealthKeepsItsOwn() = runBlocking {
        val restarts = mutableListOf<String>()
        val client = actionClient { request ->
            if (request.method == "POST" && request.url.encodedPath == "/api/gateway/restart") restarts += request.url.encodedQuery.orEmpty()
            when {
                request.url.encodedPath == "/api/actions/gateway-restart/status" && request.url.queryParameter("lines") == "1" ->
                    404 to json("detail" to "No gateway restart recorded")
                request.method == "POST" && request.url.encodedPath == "/api/gateway/restart" ->
                    200 to json("ok" to true, "pid" to 51, "name" to "gateway-restart")
                request.url.encodedPath == "/api/actions/gateway-restart/status" ->
                    200 to json("name" to "gateway-restart", "pid" to 51, "running" to false, "exit_code" to 0, "lines" to linesJson())
                else -> error("Unexpected synthetic request ${request.method} ${request.url}")
            }
        }
        assertTrue(executeNativeServerAction(client, "/api/gateway/restart", withProfile = false) { }.succeeded)
        assertTrue(executeNativeServerAction(client, "/api/gateway/restart") { }.succeeded)
        assertEquals(2, restarts.size)
        assertFalse("the doctor restarts Hermes' own gateway", restarts[0].contains("profile="))
        assertTrue("Health keeps naming its profile", restarts[1].contains("profile=default"))
    }

    @Test fun allSixteenLocalesDropRetiredKeysAndCarryTheNewLabels() {
        val catalogs = JSONObject(source("src/main/assets/native-locales.json"))
        val names = mutableListOf<String>()
        val keys = catalogs.keys()
        while (keys.hasNext()) names += keys.next()
        assertEquals(16, names.size)
        val required = listOf("saved file versions", "older versions", "run checkup", "open logs", "already running", "restart hermes", "didn't come back")
        for (name in names) {
            val catalog = catalogs.getJSONObject(name)
            assertFalse("$name still has stores", catalog.has("stores"))
            assertFalse("$name still has run doctor", catalog.has("run doctor"))
            for (key in required) {
                assertTrue("$name is missing $key", catalog.has(key))
                assertTrue("$name has a blank $key", catalog.getString(key).isNotBlank())
            }
        }
    }
}
