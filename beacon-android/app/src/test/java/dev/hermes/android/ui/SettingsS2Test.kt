package dev.hermes.android.ui

import androidx.lifecycle.SavedStateHandle
import dev.hermes.android.LogHistoryLines
import dev.hermes.android.NativePhoneSettings
import dev.hermes.android.canRetryUpdate
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ConnectionDoctorFix
import dev.hermes.android.data.ConnectionDoctorReport
import dev.hermes.android.data.ConnectionDoctorResult
import dev.hermes.android.data.ConnectionDoctorStage
import dev.hermes.android.data.ConnectionDoctorStages
import dev.hermes.android.data.ConnectionDoctorStatus
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.data.parseServerLogLine
import dev.hermes.android.readLogHistory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.CopyOnWriteArrayList

@OptIn(ExperimentalCoroutinesApi::class)
class SettingsS2Test {
    private val zone = ZoneOffset.UTC
    private val time = LocalDateTime.of(2026, 3, 2, 14, 30)
    private val now = time.toInstant(zone).toEpochMilli()
    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    private fun line(at: LocalDateTime, level: String, message: String = "Synthetic") = "${at.format(stamp)},000 $level agent.loop: $message\n"
    private fun buckets(lines: List<String>) = logHourBuckets(lines.mapNotNull(::parseServerLogLine), now, zone)

    /**
     * Hermes' `get_logs` and `_read_tail`: the level is filtered from the last max(20 × count, 2000) lines of the file only (a record's
     * indented lines follow it), the newest `count` of those are searched, and at most 500 come back. A search counts 2000.
     */
    private fun answer(file: List<String>, query: Map<String, String>): List<String> {
        val minimum = listOf("", "INFO", "WARNING", "ERROR").indexOf(query["level"].orEmpty())
        var kept = false
        val lines = minOf(query.getValue("lines").toInt(), 500)
        val needle = query["search"].orEmpty()
        val count = if (needle.isEmpty()) lines else 2000
        val matching = file.takeLast(maxOf(count * 20, 2000)).filter { row ->
            val level = parseServerLogLine(row)?.level
            if (level != null) kept = listOf("DEBUG", "INFO", "WARNING", "ERROR").indexOf(level) >= minimum
            kept
        }
        return matching.takeLast(count).filter { it.contains(needle, ignoreCase = true) }.takeLast(lines)
    }

    private fun hermes(file: List<String>, asked: MutableList<Map<String, String>>): suspend (Map<String, String>) -> List<String> =
        { query -> asked += query; answer(file, query) }

    @Test fun aBusyDayIsDrawnHourByHourAsTheFileHasIt() = runTest {
        val file = listOf(line(time.minusHours(30), "ERROR"), line(time.minusHours(20), "ERROR"), line(time.minusHours(10), "ERROR")) +
            listOf(2L, 1L).flatMap { ago -> (0 until 300).flatMap { listOf(line(time.minusHours(ago), "WARNING"), "  Traceback frame\n") } } +
            List(300) { line(time, "INFO") }
        val asked = mutableListOf<Map<String, String>>()
        val history = readLogHistory("agent", "", { now }, zone, read = hermes(file, asked))
        assertEquals(buckets(file), buckets(history))
        assertEquals("WARNING", asked.first()["level"])
        assertEquals("$LogHistoryLines", asked.first()["lines"])
    }

    @Test fun anErrorBuriedUnderRoutineLinesIsStillFound() = runTest {
        // More routine lines than Hermes reads for a level (10,000), fewer than it reads for a search.
        val file = listOf(line(time.minusHours(6), "ERROR")) + List(12_000) { line(time, "INFO") }
        val history = readLogHistory("agent", "", { now }, zone, read = hermes(file, mutableListOf()))
        assertEquals(1, buckets(history)[LogStripHours - 1 - 6])
    }

    @Test fun aLogThatReachesBackADayIsOneReadAndAPickedErrorLevelStaysErrorsOnly() = runTest {
        val asked = mutableListOf<Map<String, String>>()
        val file = listOf(line(time.minusHours(30), "ERROR"), line(time, "WARNING"), line(time, "ERROR"))
        val history = readLogHistory("errors", "ERROR", { now }, zone, read = hermes(file, asked))
        assertEquals(1, asked.size)
        assertEquals("ERROR", asked.single()["level"])
        assertEquals(2, history.size)
    }

    @Test fun aSecondReadNeverAsksAPastHourAndItsBarsAreStillTheFiles() = runTest {
        val asked = mutableListOf<Map<String, String>>()
        val file = (listOf(line(time.minusHours(3), "ERROR")) + List(400) { line(time.minusHours(1), "WARNING") } + List(200) { line(time, "WARNING") }).toMutableList()
        val held = readLogHistory("errors", "", { now }, zone, read = hermes(file, asked))
        assertEquals(buckets(file), buckets(held))
        asked.clear()
        file += line(time.plusMinutes(1), "ERROR")
        val again = readLogHistory("errors", "", { now + 90_000L }, zone, held, now, hermes(file, asked))
        val stamps = asked.map { it["search"].orEmpty() }.filter { it.isNotEmpty() }
        assertTrue("asked again: $stamps", stamps.all { it == "2026-03-02 14:" })
        assertEquals(buckets(file), buckets(again))
    }

    /** The Logs page of [file] behind the fake Hermes: [reads] holds the strip's searches, and they fail while [down]. */
    private class LogsPage(val load: () -> Unit, val controller: NativePhoneSettings) {
        var clock = 0L
        var down = false
        val reads = CopyOnWriteArrayList<String>()
    }

    private fun TestScope.logsPage(file: List<String>, use: LogsPage.() -> Unit) {
        lateinit var page: LogsPage
        val client = BeaconClient(AuthContext("https://s2.synthetic.example", emptyList(), owner = "synthetic-s2", nativeProvider = "basic"), null, persistContext = false) { builder ->
            builder.addInterceptor { chain ->
                val url = chain.request().url
                val query = url.queryParameterNames.associateWith { url.queryParameter(it).orEmpty() }
                val strip = query["lines"] == "$LogHistoryLines"
                if (strip) page.reads += query["search"].orEmpty()
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (strip && page.down) 500 else 200).message("Fixture")
                    .body(json("lines" to JSONArray(answer(file, query))).toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        val worker = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val controller = NativePhoneSettings(worker, SavedStateHandle(), now = { page.clock }) { client }
            // Done means the page's read and the strip's read beside it have both ended.
            page = LogsPage({
                controller.loadServer("Logs")
                val deadline = System.nanoTime() + 10_000_000_000L
                while (worker.coroutineContext[Job]!!.children.any { it.isActive }) {
                    testScheduler.runCurrent(); check(System.nanoTime() < deadline) { "log fixture did not settle: ${page.reads}" }; Thread.sleep(1)
                }
                testScheduler.runCurrent()
            }, controller)
            page.clock = time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            page.use()
        } finally { worker.cancel(); client.closeNative() }
    }

    @Test(timeout = 30_000) fun followAsksForAPastHourOnceAndNeverAgainWithinHalfAMinute() = runTest {
        logsPage(listOf(line(time.minusHours(3), "ERROR")) + List(600) { line(time, "WARNING") }) {
            load()
            assertTrue(controller.logHistory.value?.lines != null)
            val stamps = reads.filter { it.isNotEmpty() }
            assertEquals("each stamp once on the first read", stamps.distinct(), stamps)
            reads.clear()
            clock += 1_500
            load()
            assertEquals("Follow inside half a minute asks nothing", emptyList<String>(), reads.toList())
            clock += 30_000
            load()
            assertEquals("the newest lines and the running hour", listOf("", "2026-03-02 14:"), reads.toList())
            reads.clear()
            down = true
            clock += 30_000
            load()
            clock += 1_500
            load()
            assertEquals("a failed read waits its half minute too", listOf(""), reads.toList())
            assertTrue("the strip already shown stays", controller.logHistory.value?.lines != null)
        }
    }

    @Test(timeout = 30_000) fun aFailedFirstStripReadStopsLoadingAndTheNextOneDrawsIt() = runTest {
        logsPage(listOf(line(time, "ERROR"))) {
            down = true
            load()
            assertNotNull("the page is no longer loading", controller.logHistory.value)
            assertNull("and nothing is drawn as an empty day", controller.logHistory.value?.lines)
            down = false
            clock += 30_000
            load()
            assertEquals(1, controller.logHistory.value?.lines?.size)
        }
    }

    @Test fun aPickedHourComesFromThePageOnlyWhenThePageHasAllOfIt() {
        val early = line(time.minusHours(4), "ERROR")
        val history = listOf(early)
        val recent = List(3) { line(time, "INFO") }
        assertEquals(history, logLinesForHour(recent, history, 19, now, zone))
        val whole = listOf(early, line(time.minusHours(4), "INFO")) + recent
        assertEquals(whole, logLinesForHour(whole, history, 19, now, zone))
        assertEquals(recent, logLinesForHour(recent, history, -1, now, zone))
    }

    // 380

    @Test fun aBeatIsLostOnlyWhenTheReadFailedAndItIsPastItsStaleLine() {
        assertTrue(serverBeatLost(true, ServerBeatStaleSeconds + 1L))
        assertFalse(serverBeatLost(true, ServerBeatStaleSeconds.toLong()))
        assertFalse("a working read never turns stale by the phone's clock", serverBeatLost(false, 100_000L))
        assertFalse(serverBeatLost(true, null))
    }

    // 125

    @Test fun theSystemLineNamesTheFirstFailedStepElseSaysAllGood() {
        fun step(stage: ConnectionDoctorStage, status: ConnectionDoctorStatus, line: String) = ConnectionDoctorResult(stage, status, line)
        val passed = ConnectionDoctorStages.map { step(it, ConnectionDoctorStatus.Passed, "Synthetic") }
        val failed = listOf(step(ConnectionDoctorStage.Connection, ConnectionDoctorStatus.Passed, "Connected"),
            step(ConnectionDoctorStage.Hermes, ConnectionDoctorStatus.Failed, "Hermes isn't running on your computer"),
            step(ConnectionDoctorStage.SignIn, ConnectionDoctorStatus.Skipped, "Earlier check failed"))
        fun words(report: ConnectionDoctorReport) = systemDoctorLine(report) { it }
        assertEquals("Hermes: Hermes isn't running on your computer", words(ConnectionDoctorReport(failed, ConnectionDoctorFix.RestartGateway)))
        assertEquals("Phone and computer: all good", words(ConnectionDoctorReport(passed, null)))
        assertEquals("Connection: Reconnect", words(ConnectionDoctorReport(passed, ConnectionDoctorFix.Reconnect)))
    }

    // 385

    private fun receipt(outcome: String, vararg stages: Pair<String, String>): JSONObject = json("outcome" to outcome, "stop_reason" to "Synthetic stop",
        "stages" to JSONArray().also { array -> stages.forEach { array.put(json("name" to it.first, "outcome" to it.second)) } })

    private fun states(receipt: JSONObject) = updateSteps(receipt, running = false).associate { it.name to it.state }

    @Test fun aFailedRunMarksTheStepItStoppedInWithHermesReason() {
        val steps = updateSteps(receipt("failed", "plan" to "success", "snapshot" to "failed"), running = false)
        assertEquals(UpdateStepState.Failed, steps.first { it.name == "apply" }.state)
        assertEquals("Synthetic stop", steps.first { it.name == "apply" }.reason)
        assertEquals(UpdateStepState.Pending, steps.first { it.name == "deps" }.state)
        val coded = updateSteps(receipt("failed", "plan" to "failed", "snapshot" to "success").put("stop_reason", "sys.exit(1)"), running = false)
        assertEquals(UpdateStepState.Failed, coded.first { it.name == "apply" }.state)
        assertEquals("", coded.first { it.name == "apply" }.reason)
    }

    @Test fun aStepHermesMarkedFailedCarriesItsOwnFollowUpAndNoOtherStepIsBlamed() {
        val receipt = receipt("failed", "plan" to "success", "apply" to "success", "deps" to "failed")
            .put("followups", JSONArray().put(json("step" to "dependencies", "reason" to "Synthetic dependency reason")))
        val steps = updateSteps(receipt, running = false)
        assertEquals("Synthetic dependency reason", steps.first { it.name == "deps" }.reason)
        assertEquals(1, steps.count { it.state == UpdateStepState.Failed })
    }

    @Test fun aRunThatDidNotFailBlamesNothing() {
        assertFalse(UpdateStepState.Failed in states(receipt("success", "plan" to "success", "apply" to "skipped")).values)
        assertFalse(UpdateStepState.Failed in states(receipt("refused")).values)
    }

    @Test fun retrySitsUnderTheStepTheRunEndedIn() {
        assertEquals("snapshot", retriedStep(updateSteps(receipt("interrupted", "plan" to "success"), running = false)))
        assertEquals("deps", retriedStep(updateSteps(receipt("success", "plan" to "success", "snapshot" to "failed",
            "apply" to "success", "deps" to "failed", "build" to "success", "restart" to "success"), running = false)))
        assertNull("the run went on past its failed backup", retriedStep(updateSteps(receipt("success", "plan" to "success",
            "snapshot" to "failed", "apply" to "success", "deps" to "success", "build" to "success", "restart" to "success"), running = false)))
    }

    @Test fun retryIsForAFinishedRunThatNeedsIt() {
        val ended = receipt("failed", "plan" to "success").put("action_id", "a").put("started_at", "2026-01-01T10:00:00Z").put("finished_at", "2026-01-01T10:01:00Z")
        val state = NativeServerState(updateStatusFresh = true, requestedAt = "2026-01-01T09:00:00Z", requestedActionId = "a",
            receipt = json("receipt" to ended), update = json("can_apply" to true, "update_available" to false))
        assertTrue(state.canRetryUpdate)
        assertFalse(state.copy(hostBusy = true).canRetryUpdate)
        assertTrue("the page checking again does not grey it", state.copy(updateStatusFresh = false).canRetryUpdate)
        val partly = JSONObject(ended.toString()).put("outcome", "success").put("stages", JSONArray().put(json("name" to "deps", "outcome" to "failed")))
        assertTrue("Hermes calls a failed dependency step a success", state.copy(receipt = json("receipt" to partly)).canRetryUpdate)
        assertFalse(state.copy(receipt = json("receipt" to ended.put("outcome", "success"))).canRetryUpdate)
    }

    // 381

    @Test fun aSwitchedOffPlatformIsGreyAndAnUnknownWordHasNoDot() {
        for (word in listOf("disabled", "disconnected", "paused", "stopped")) assertEquals(word, SettingsStatus.Off, serverPlatformStatus(word))
        assertEquals(null, serverPlatformStatus("synthetic-new-word"))
    }
}
