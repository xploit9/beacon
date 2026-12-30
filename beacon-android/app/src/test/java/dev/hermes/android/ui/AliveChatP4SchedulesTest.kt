package dev.hermes.android.ui

import dev.hermes.android.CompletionResult
import dev.hermes.android.CompletionStatus
import dev.hermes.android.Message
import dev.hermes.android.ScheduledFooterState
import dev.hermes.android.completionResult
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.newestScheduledPostJobs
import dev.hermes.android.scheduledFooterState
import dev.hermes.android.scheduledJobForCompletion
import dev.hermes.android.tasks.ScheduleWhenWords
import dev.hermes.android.tasks.scheduleNextRun
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AliveChatP4SchedulesTest {
    private val nextRunWords = ScheduleWhenWords(due = "Due now", minutes = "in {0} min", today = "{0}", tomorrow = "Tomorrow {0}")

    private fun job(id: String, name: String, next: String, deliver: String = "phone:thread-a", state: String = "scheduled", enabled: Boolean = true): JSONObject =
        json("id" to id, "name" to name, "deliver" to deliver, "enabled" to enabled, "state" to state, "next_run_at" to next)

    private fun cron(name: String, jobId: String = "", report: String = "All clear"): Message = Message.from(json(
        "role" to "user", "display_kind" to "cron_delivery",
        "content" to "[Cron delivery: $name]\n$report",
        "display_metadata" to json("job" to name).apply { if (jobId.isNotBlank()) put("job_id", jobId) },
    ), 0)

    @Test fun aCronPostKeepsTheJobIdHermesAlreadySends() {
        val current = completionResult(json(
            "role" to "user", "display_kind" to "cron_delivery", "content" to "[Cron delivery: Morning brief]\nAll clear",
            "display_metadata" to json("job" to "Morning brief", "job_id" to "job-morning-1"),
        ))!!
        assertEquals("job-morning-1", current.jobId)

        val older = completionResult(json(
            "role" to "user", "display_kind" to "cron_delivery", "content" to "[Cron delivery: Morning brief]\nAll clear",
            "display_metadata" to json("job" to "Morning brief"),
        ))!!
        assertEquals("", older.jobId)
    }

    @Test fun thePostsOwnJobIdWinsAndAMissingOrLegacyPostHasNoFooter() {
        val jobs = listOf(job("job-1", "Morning brief", "2027-01-01T08:00:00+04:00"), job("job-2", "Other brief", "2027-01-02T08:00:00+04:00"))
        val byId = scheduledJobForCompletion(CompletionResult("cron", "Morning brief", "", CompletionStatus.Done, "job-2"), jobs)
        assertEquals("job-2", byId?.string("id"))
        // A post whose own job id is gone never borrows another job with the same name.
        assertNull(scheduledJobForCompletion(CompletionResult("cron", "Other brief", "", CompletionStatus.Done, "deleted-job"), jobs))
        assertNull(scheduledJobForCompletion(CompletionResult("cron", "Other brief", "", CompletionStatus.Done), jobs))
        assertNull(scheduledJobForCompletion(CompletionResult("cron", "Missing job", "", CompletionStatus.Done, "deleted-job"), jobs))
        assertNull(scheduledJobForCompletion(CompletionResult("process", "Other brief", "", CompletionStatus.Done, "job-2"), jobs))
    }

    @Test fun theNewestPostForEachMatchedJobOwnsTheFooter() {
        val jobs = listOf(job("job-1", "Morning brief", "2027-01-01T08:00:00+04:00"), job("job-2", "Other brief", "2027-01-02T08:00:00+04:00"))
        val older = cron("Morning brief", "job-1").copy(id = "older")
        val newer = cron("Morning brief", "job-1").copy(id = "newer")
        val other = cron("Other brief", "job-2").copy(id = "other")
        val unmatched = cron("Removed brief", "gone").copy(id = "unmatched")

        val owners = newestScheduledPostJobs(listOf(older, other, newer, unmatched), jobs)

        assertEquals(mapOf("newer" to "job-1", "other" to "job-2"), owners.mapValues { it.value.string("id") })
    }

    // ROW 524: a post whose job name Hermes never wrote shows no name at all, and never one this app made up.
    @Test fun aSchedulePostThatNamesNoJobShowsNoNameOfItsOwn() {
        val unnamed = requireNotNull(completionResult(json(
            "role" to "user", "display_kind" to "cron_delivery", "content" to "[Cron delivery: ]\nAll clear",
        )))
        assertEquals("", unnamed.title)
        assertEquals("All clear", unnamed.report)
        assertEquals("Morning brief", cron("Morning brief").completion?.title)
    }

    @Test fun aPausedJobKeepsItsFooterAndARetiredOrErroredOneHasNone() {
        val post = cron("Morning brief", "job-1").copy(id = "post")
        val paused = job("job-1", "Morning brief", "2027-01-01T08:00:00+04:00", state = "paused", enabled = false)
        val completed = job("job-1", "Morning brief", "2027-01-01T08:00:00+04:00", state = "completed", enabled = false)
        val errored = job("job-1", "Morning brief", "2027-01-01T08:00:00+04:00", state = "error")

        assertEquals(ScheduledFooterState.Active, scheduledFooterState(job("live", "Morning brief", "2027-01-01T08:00:00+04:00")))
        assertEquals(ScheduledFooterState.Paused, scheduledFooterState(paused))
        assertEquals(ScheduledFooterState.None, scheduledFooterState(completed))
        assertEquals(ScheduledFooterState.None, scheduledFooterState(errored))
        assertEquals(mapOf("post" to "job-1"), newestScheduledPostJobs(listOf(post), listOf(paused)).mapValues { it.value.string("id") })
        assertTrue(newestScheduledPostJobs(listOf(post), listOf(completed)).isEmpty())
        assertTrue(newestScheduledPostJobs(listOf(post), listOf(errored)).isEmpty())
    }

    @Test fun theFooterSaysPausedAndReadsTheNextRunInThePhoneZone() {
        val now = Instant.parse("2026-12-17T02:00:00Z")
        val london = ZoneId.of("Europe/London")
        val hermes = ZoneId.of("Asia/Dubai")
        val next = ZonedDateTime.of(2026, 12, 17, 8, 0, 0, 0, hermes).toOffsetDateTime().toString()
        val best: (Locale, String) -> String? = { _, _ -> null }
        val active = job("job-1", "Morning brief", next)
        val paused = active.copy().put("state", "paused").put("enabled", false)
        val completed = active.copy().put("state", "completed").put("enabled", false)
        val errored = active.copy().put("state", "error")

        // 08:00 in Hermes' Asia/Dubai zone is 04:00 in the owner's Europe/London phone zone.
        assertEquals("Next 04:00", scheduledFooterLine(active, now, london, true, Locale.US, nextRunWords, "Next {0}", "Not scheduled", "Paused"))
        assertEquals("04:00", threadNextRunTime("thread-a", listOf(active), now, is24Hour = true, locale = Locale.US, zone = london, words = nextRunWords, best = { _, _ -> null }))
        assertEquals("04:00", scheduleNextRun(next, "", nextRunWords, now, london, true, Locale.US, best))
        assertEquals("Paused", scheduledFooterLine(paused, now, london, true, Locale.US, nextRunWords, "Next {0}", "Not scheduled", "Paused"))
        assertEquals("", scheduledFooterLine(completed, now, london, true, Locale.US, nextRunWords, "Next {0}", "Not scheduled", "Paused"))
        assertEquals("", scheduledFooterLine(errored, now, london, true, Locale.US, nextRunWords, "Next {0}", "Not scheduled", "Paused"))
    }

    @Test fun aPausedJobsFooterRendersRunningUntilItsExecutionEnds() {
        val paused = job("job-1", "Morning brief", "2027-01-01T08:00:00+04:00", state = "paused", enabled = false)
        val live = paused.copy().put("live_execution", json("run_id" to "run-1", "state" to "running"))
        val now = Instant.parse("2026-12-17T02:00:00Z")
        fun line(job: JSONObject) = scheduledFooterLine(job, now, ZoneId.of("UTC"), true, Locale.US, nextRunWords, "Next {0}", "Not scheduled", "Paused")
        assertEquals("Running", line(live))
        assertEquals("Paused", line(paused))
    }

    @Test fun threadNextRunUsesThePhoneZoneAndSkipsPausedEndedOrErroredJobs() {
        val jobs = listOf(
            json("id" to "paused", "name" to "Paused", "deliver" to "phone:thread-a", "enabled" to false, "state" to "paused", "next_run_at" to "2026-12-17T03:00:00Z"),
            json("id" to "ended", "name" to "Ended", "deliver" to "phone:thread-a", "enabled" to true, "state" to "completed", "next_run_at" to "2026-12-17T03:30:00Z"),
            json("id" to "errored", "name" to "Errored", "deliver" to "phone:thread-a", "enabled" to true, "state" to "error", "next_run_at" to "2026-12-17T03:35:00Z"),
            job("other-thread", "Other thread", "2026-12-17T03:40:00Z", "phone:thread-b"),
            job("first", "First active", "2026-12-17T04:00:00Z", "phone:thread-a,local"),
            job("later", "Later active", "2026-12-17T05:00:00Z"),
        )

        val text = threadNextRunTime(
            "thread-a", jobs, Instant.parse("2026-12-17T02:00:00Z"),
            is24Hour = true, locale = Locale.US, zone = ZoneId.of("Asia/Dubai"), words = nextRunWords, best = { _, _ -> null },
        )

        assertEquals("08:00", text)
        assertEquals("", threadNextRunTime("thread-c", jobs, Instant.parse("2026-12-17T02:00:00Z"), locale = Locale.US, zone = ZoneId.of("Asia/Dubai"), words = nextRunWords, best = { _, _ -> null }))
    }

    @Test fun theSoonestRunStaysKnownAfterItsTimePassesSoHistoryCanReadItAgain() {
        val now = Instant.parse("2026-12-17T02:00:00Z")
        val overdue = job("job-1", "Morning brief", "2026-12-17T01:59:00Z")
        val next = job("job-2", "Later brief", "2026-12-17T02:30:00Z")

        assertEquals(Instant.parse("2026-12-17T01:59:00Z"), threadNextRunInstant("thread-a", listOf(overdue)))
        assertEquals("", threadNextRunTime("thread-a", listOf(overdue), now, is24Hour = true, locale = Locale.US, zone = ZoneId.of("Europe/London"), words = nextRunWords, best = { _, _ -> null }))
        assertEquals("in 30 min", threadNextRunTime("thread-a", listOf(overdue, next), now, is24Hour = true, locale = Locale.US, zone = ZoneId.of("Europe/London"), words = nextRunWords, best = { _, _ -> null }))
        val advanced = overdue.copy().put("next_run_at", "2026-12-17T02:59:00Z")
        assertEquals(Instant.parse("2026-12-17T02:59:00Z"), threadNextRunInstant("thread-a", listOf(advanced)))
    }
}
