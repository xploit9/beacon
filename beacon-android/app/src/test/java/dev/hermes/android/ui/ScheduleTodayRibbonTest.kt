package dev.hermes.android.ui

import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.screenReadCacheable
import dev.hermes.android.tasks.NativeSchedules
import dev.hermes.android.tasks.comingRuns
import dev.hermes.android.tasks.openScheduleRuns
import dev.hermes.android.tasks.scheduleHistoryQuery
import dev.hermes.android.tasks.scheduleRunLive
import dev.hermes.android.tasks.scheduleState
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** Row 425: one line per job for today, a dot for each run it had and a ring for each still to come. */
class ScheduleTodayRibbonTest {
    private val dubai = ZoneId.of("Asia/Dubai")
    private val newYork = ZoneId.of("America/New_York")
    private fun at(text: String): Instant = OffsetDateTime.parse(text).toInstant()
    private val now = at("2026-12-21T12:05:00+04:00") // a Monday
    private val midnight = at("2026-12-22T00:00:00+04:00")

    private fun cron(expr: String, next: String, vararg more: Pair<String, Any?>) =
        json("id" to "job", "state" to "scheduled", "next_run_at" to next, "schedule" to json("kind" to "cron", "expr" to expr), *more)
    private fun every(minutes: Int, next: String, vararg more: Pair<String, Any?>) =
        json("id" to "job", "state" to "scheduled", "next_run_at" to next, "schedule" to json("kind" to "interval", "minutes" to minutes), *more)
    private fun run(time: String, reason: String = "cron_complete") = json("started_at" to at(time).epochSecond, "end_reason" to reason, "is_active" to false)
    private fun history(vararg runs: JSONObject) = json("runs" to JSONArray(runs.toList()))
    private fun lanes(jobs: List<JSONObject>, time: Instant = now, reads: Map<String, JSONObject> = emptyMap()) =
        todayLanes(jobs, time, dubai, "Asia/Dubai", { it.getString("id") }) { reads[it] }
    private fun clocks(runs: List<Instant>, zone: ZoneId = dubai) = runs.map { it.atZone(zone).toLocalTime().toString() }

    @Test fun beaconsOwnWatchHasRingsUntilItsLastRunOfTheDay() {
        val rings = clocks(comingRuns(cron("*/15 7-21 * * *", "2026-12-21T12:15:00+04:00"), now, midnight, "Asia/Dubai"))
        assertEquals("12:15", rings.first())
        assertEquals("21:45", rings.last())
        assertEquals(39, rings.size)
    }

    @Test fun aWeekdayRuleHasNoRingOnAFreeDay() {
        // Friday's run is still the next one Hermes wrote, so only the rule itself keeps Sunday empty.
        val job = cron("0 9,18 * * 1-5", "2026-12-18T18:00:00+04:00")
        assertEquals(emptyList<Instant>(), comingRuns(job, at("2026-12-20T08:00:00+04:00"), at("2026-12-21T00:00:00+04:00"), "Asia/Dubai"))
        assertEquals(listOf("18:00"), clocks(comingRuns(cron("0 9,18 * * 1-5", "2026-12-21T18:00:00+04:00"), now, midnight, "Asia/Dubai")))
    }

    @Test fun repeatsLeftAndAPausedJobLimitTheRings() {
        fun repeat(times: Int, completed: Int) = "repeat" to json("times" to times, "completed" to completed)
        assertEquals(listOf("13:00", "14:00"), clocks(comingRuns(every(60, "2026-12-21T13:00:00+04:00", repeat(3, 1)), now, midnight, "")))
        assertEquals(listOf("12:15"), clocks(comingRuns(cron("*/15 * * * *", "2026-12-21T12:15:00+04:00", repeat(5, 4)), now, midnight, "")))
        assertEquals("the run that is due now is the last one", emptyList<Instant>(), comingRuns(every(60, "2026-12-21T12:05:00+04:00", repeat(3, 2)), now, midnight, ""))
        assertEquals(emptyList<Instant>(), comingRuns(cron("*/15 * * * *", "2026-12-21T12:15:00+04:00", "state" to "paused"), now, midnight, ""))
        assertEquals(emptyList<Instant>(), comingRuns(every(60, "2026-12-21T13:00:00+04:00", "state" to "completed"), now, midnight, ""))
    }

    @Test fun aRuleItCannotReadKeepsTheOneRunHermesNames() {
        for (rule in listOf("0 13,15 1 * 1", "0 13,15 * 12 *", "@daily"))
            assertEquals(rule, listOf("13:00"), clocks(comingRuns(cron(rule, "2026-12-21T13:00:00+04:00"), now, midnight, "Asia/Dubai")))
        assertEquals("tomorrow's run is no ring today", emptyList<Instant>(), comingRuns(cron("@daily", "2026-12-22T00:00:00+04:00"), now, midnight, "Asia/Dubai"))
    }

    @Test fun theRuleIsReadOnHermesClockNotThePhones() {
        // 09:00 and 17:00 in New York are 18:00 and 02:00 in Dubai: the second is tomorrow on this phone.
        val job = cron("0 9,17 * * *", "2026-12-21T09:00:00-05:00")
        assertEquals(listOf("18:00"), clocks(comingRuns(job, now, midnight, "America/New_York")))
        assertEquals("without a zone, Hermes' own offset", listOf("18:00"), clocks(comingRuns(job, now, midnight, "")))
        assertEquals("a job's own zone wins", listOf("18:00"), clocks(comingRuns(cron("0 9,17 * * *", "2026-12-21T09:00:00-05:00", "timezone" to "America/New_York"), now, midnight, "Asia/Dubai")))
    }

    @Test fun clockChangeDaysKeepHermesTimesAndTheNeedleMovesForward() {
        val rule = "30 1,2,9 * * *"
        // 1 Nov 2026: 01:30 happens twice and Hermes runs the first.
        val autumn = comingRuns(cron(rule, "2026-11-01T01:30:00-04:00"), at("2026-11-01T00:00:00-04:00"), at("2026-11-02T00:00:00-05:00"), "America/New_York")
        assertEquals(listOf(at("2026-11-01T01:30:00-04:00"), at("2026-11-01T02:30:00-05:00"), at("2026-11-01T09:30:00-05:00")), autumn)
        // 14 Mar 2027: 02:30 does not exist and becomes 03:30.
        val spring = comingRuns(cron(rule, "2027-03-14T01:30:00-05:00"), at("2027-03-14T00:00:00-05:00"), at("2027-03-15T00:00:00-04:00"), "America/New_York")
        assertEquals(listOf("01:30", "03:30", "09:30"), clocks(spring, newYork))
        assertEquals(1.5f / 25f, todayFraction(at("2026-11-01T01:30:00-04:00"), newYork), .0001f)
        assertEquals(2.5f / 25f, todayFraction(at("2026-11-01T01:30:00-05:00"), newYork), .0001f)
        assertEquals(0f, todayFraction(at("2026-12-21T00:00:00+04:00"), dubai), 0f)
    }

    @Test fun aRunDueAtTwoThatEndsAtThreeMinutesPastIsWatchedUntilItsDotIsThere() {
        val before = every(60, "2026-12-21T14:00:00+04:00", "last_run_at" to "2026-12-21T13:01:00+04:00")
        assertTrue(openScheduleRuns(emptyMap(), listOf(before), at("2026-12-21T13:59:30+04:00")).isEmpty())
        val due = openScheduleRuns(emptyMap(), listOf(before), at("2026-12-21T14:00:30+04:00"))
        assertEquals(mapOf("job" to at("2026-12-21T14:00:00+04:00")), due)
        // Hermes moved the next run on and still works on this one.
        val running = every(60, "2026-12-21T15:00:00+04:00", "last_run_at" to "2026-12-21T13:01:00+04:00",
            "live_execution" to json("status" to "running", "claimed_at" to "2026-12-21T14:00:05+04:00", "started_at" to "2026-12-21T14:00:06+04:00"))
        assertEquals(due, openScheduleRuns(due, listOf(running), at("2026-12-21T14:01:30+04:00")))
        assertTrue(scheduleRunLive(running))
        assertEquals("Running", scheduleState(running))
        assertEquals(RunTick.Running, lanes(listOf(running), at("2026-12-21T14:01:30+04:00")).single().past.single().outcome)
        val ended = every(60, "2026-12-21T15:00:00+04:00", "last_run_at" to "2026-12-21T14:03:00+04:00")
        assertTrue(openScheduleRuns(due, listOf(ended), at("2026-12-21T14:03:30+04:00")).isEmpty())
        val dot = lanes(listOf(ended), at("2026-12-21T14:03:30+04:00"), mapOf("job" to history(run("2026-12-21T14:00:06+04:00")))).single().past.single()
        assertEquals(at("2026-12-21T14:00:06+04:00") to RunTick.Ok, dot.time to dot.outcome)
    }

    @Test fun aRunFirstSeenLiveIsWatchedFromThen() {
        val live = every(60, "2026-12-21T13:00:00+04:00", "last_run_at" to "2026-12-21T11:01:00+04:00", "live_execution" to json("status" to "running"))
        val open = openScheduleRuns(emptyMap(), listOf(live), now)
        assertEquals(mapOf("job" to now), open)
        assertEquals("the first sight counts, so the watch can end", open, openScheduleRuns(open, listOf(live), now.plusSeconds(1800)))
    }

    @Test fun lanesStartWithTheNextRunAndEndWithTheOldestFinishedJob() {
        fun named(id: String, next: String = "", last: String? = null) = json("id" to id, "state" to if (next.isBlank()) "completed" else "scheduled", "next_run_at" to next, "last_run_at" to last)
        val jobs = listOf(named("early"), named("late"), named("evening", "2026-12-21T20:00:00+04:00"), named("soon", "2026-12-21T13:00:00+04:00"), named("tomorrow", "2026-12-22T09:00:00+04:00"))
        val reads = mapOf("early" to history(run("2026-12-21T08:00:00+04:00"), run("2026-12-20T08:00:00+04:00")), "late" to history(run("2026-12-21T11:00:00+04:00")))
        val lanes = lanes(jobs, reads = reads)
        assertEquals(listOf("soon", "evening", "late", "early"), lanes.map { it.id })
        assertEquals("yesterday's run is not today's", 1, lanes.last().past.size)
    }

    @Test fun marksCloserThanOneDotAreOneWithTheWorstOutcome() {
        fun mark(fraction: Float, outcome: RunTick?) = TodayMark(now, fraction, outcome)
        val merged = mergeTodayMarks(listOf(mark(.10f, RunTick.Ok), mark(.11f, RunTick.Failed), mark(.115f, RunTick.Running), mark(.121f, RunTick.Ok), mark(.13f, RunTick.Skipped)), .02f)
        assertEquals(listOf(.10f to RunTick.Failed, .121f to RunTick.Skipped), merged.map { it.fraction to it.outcome })
        assertEquals(listOf(.5f, .6f), mergeTodayMarks(listOf(mark(.5f, null), mark(.51f, null), mark(.6f, null)), .05f).map { it.fraction })
    }

    @Test fun onlyAJobThatRunsMoreThanTwentyTimesADayAsksForAHundredRuns() {
        fun limit(job: JSONObject) = scheduleHistoryQuery(job).getValue("limit")
        assertEquals("100", limit(cron("*/15 7-21 * * *", "")))
        assertEquals("100", limit(every(60, "")))
        assertEquals("20", limit(every(72, "")))
        assertEquals("20", limit(cron("0 9 * * *", "")))
        assertEquals("20", limit(json("id" to "job", "schedule" to json("kind" to "once"))))
    }

    /** An answer that is not kept has no time either, and then every new list reads every job's runs again. */
    @Test fun aRunAnswerIsKeptWithTheTimeItWasRead() {
        for (job in listOf(every(60, ""), cron("0 9 * * *", ""))) assertTrue(screenReadCacheable("/api/crons/history", scheduleHistoryQuery(job), "default"))
    }

    @Test fun aRunAnswerKeepsOnlyWhatTheRunsShow() = runBlocking<Unit> {
        val row = json("id" to "s1", "session_id" to "s1", "title" to "Digest", "started_at" to 1.5, "ended_at" to 9.5, "end_reason" to "cron_complete", "is_active" to false, "scheduler_owned" to true, "system_prompt" to "long", "cwd" to "C:/x", "preview" to "the prompt")
        val script = json("id" to "cron_output:schedule-1:1", "title" to "OK \u00b7 Script-only run", "started_at" to 1.0, "ended_at" to 1.0, "preview" to "x".repeat(3_000) + "disk is fine")
        val server = MockWebServer().apply { enqueue(MockResponse().setBody(json("runs" to JSONArray(listOf(row, script)), "limit" to 20).toString())); start() }
        val client = BeaconClient(AuthContext("https://schedule.example.com", emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()).build())
            }
        }
        try {
            val kept = NativeSchedules(client).call("/api/crons/history", scheduleHistoryQuery(json("id" to "schedule-1")), "GET", null).rows("runs")
            assertEquals(setOf("id", "session_id", "title", "started_at", "ended_at", "end_reason", "is_active", "scheduler_owned"), kept.first().keys().asSequence().toSet())
            assertEquals("a script's output is on its row", 2_000 to true, kept.last().optString("preview").let { it.length to it.endsWith("disk is fine") })
            val asked = server.takeRequest(3, TimeUnit.SECONDS)!!.requestUrl!!
            assertEquals("/api/cron/jobs/schedule-1/runs" to "20", asked.encodedPath to asked.queryParameter("limit"))
            assertEquals("default", asked.queryParameter("profile"))
        } finally {
            client.closeNative()
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }
}
