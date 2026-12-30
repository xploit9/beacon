package dev.hermes.android.tasks
import dev.hermes.android.core.*
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.scheduleDeliveryFailure
import dev.hermes.android.ui.nativeClockPattern
import dev.hermes.android.ui.nativeDateTimePattern
import dev.hermes.android.ui.platformBestPattern
import dev.hermes.android.ui.scheduleInstant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.Duration
import java.time.Instant
/** Schedules showed 24-hour time before the phone's setting counted, so that stays the default; callers pass the phone's own. */
internal fun scheduleTime(
    value: String, timezone: String, empty: String, is24Hour: Boolean = true, locale: java.util.Locale,
    best: (java.util.Locale, String) -> String? = ::platformBestPattern,
): String {
    if (value.isBlank()) return empty
    return runCatching {
        val time = java.time.OffsetDateTime.parse(value)
        // Without the plugin there is no Hermes zone; Hermes wrote the time with its own offset, so that wall clock is right.
        val zone = java.util.TimeZone.getTimeZone(runCatching { java.time.ZoneId.of(timezone) }.getOrElse { time.offset })
        val pattern = nativeDateTimePattern(locale, is24Hour, withYear = true, withWeekday = false, best)
        java.text.SimpleDateFormat(pattern, locale).also { it.timeZone = zone }.format(java.util.Date.from(time.toInstant()))
    }.getOrDefault("Time unavailable")
}
/** Whole-phrase templates for [scheduleNextRun] in the phone's language; {0} is a number of minutes or a clock time. */
internal class ScheduleWhenWords(val due: String = "Due now", val minutes: String = "in {0} min", val today: String = "Today {0}", val tomorrow: String = "Tomorrow {0}")

/**
 * When a schedule runs next, in the phone's own zone and clock: "in 3 min" within the hour, then "Today 3:45 PM", "Tomorrow 8:00",
 * the weekday inside a week, else the date. [empty] stands for a job with no next run.
 */
internal fun scheduleNextRun(
    value: String, empty: String, words: ScheduleWhenWords = ScheduleWhenWords(), now: java.time.Instant = java.time.Instant.now(),
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(), is24Hour: Boolean = true, locale: java.util.Locale,
    best: (java.util.Locale, String) -> String? = ::platformBestPattern,
): String {
    if (value.isBlank()) return empty
    return runCatching {
        val at = java.time.OffsetDateTime.parse(value).toInstant()
        val seconds = java.time.Duration.between(now, at).seconds
        if (seconds <= 0) return@runCatching words.due
        if (seconds < 3600) return@runCatching words.minutes.replace("{0}", "${(seconds + 59) / 60}")
        val day = at.atZone(zone).toLocalDate()
        val days = java.time.temporal.ChronoUnit.DAYS.between(now.atZone(zone).toLocalDate(), day)
        fun format(pattern: String) = java.text.SimpleDateFormat(pattern, locale).also { it.timeZone = java.util.TimeZone.getTimeZone(zone) }.format(java.util.Date.from(at))
        val clock = format(nativeClockPattern(locale, is24Hour))
        when {
            days == 0L -> words.today.replace("{0}", clock)
            days == 1L -> words.tomorrow.replace("{0}", clock)
            days in 2L..6L -> format(best(locale, "EEE" + (if (is24Hour) "Hm" else "hm"))?.takeIf { it.isNotBlank() } ?: "EEE ${nativeClockPattern(locale, is24Hour)}")
            else -> format(nativeDateTimePattern(locale, is24Hour, withYear = day.year != now.atZone(zone).year, withWeekday = false, best))
        }
    }.getOrDefault("Time unavailable")
}


/** Row 365: how far off an agenda run is: minutes, then hours within a day, then the weekday inside a week, else the date. */
internal fun upNextAway(
    at: java.time.Instant, now: java.time.Instant, minutes: String, hours: String, due: String,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(), locale: java.util.Locale,
): String {
    val seconds = java.time.Duration.between(now, at).seconds
    return when {
        seconds <= 0 -> due
        seconds < 3600 -> minutes.replace("{0}", "${(seconds + 59) / 60}")
        seconds < 86_400 -> hours.replace("{0}", "${(seconds + 1800) / 3600}")
        else -> java.text.SimpleDateFormat(if (seconds < 6 * 86_400) "EEE" else dev.hermes.android.ui.nativeDayPattern(locale, withYear = false, withWeekday = false), locale)
            .also { it.timeZone = java.util.TimeZone.getTimeZone(zone) }.format(java.util.Date.from(at))
    }
}

/** What a schedule card's status chip shows; the screen names each through uiText. */
internal enum class ScheduleChip {
    Active, Paused, Failed, Running, Completed, Unconfirmed;
    companion object {
        fun of(job: JSONObject): ScheduleChip = when (scheduleState(job)) {
            "Paused" -> Paused
            "Completed" -> Completed
            "Running" -> Running
            "Failed" -> Failed
            "Waiting" -> Active
            else -> Unconfirmed
        }
    }
}
internal val editableScheduleFields = setOf("name", "prompt", "schedule", "deliver", "skills", "model", "provider", "reasoning_effort")
internal fun schedulePayload(body: JSONObject): JSONObject = JSONObject().apply { editableScheduleFields.forEach { key -> if (body.has(key) && !body.isNull(key)) put(key, body.opt(key)) } }
internal fun scheduleUpdates(body: JSONObject): JSONObject = schedulePayload(body).apply {
    body.optJSONObject("_original")?.let { original ->
        keys().asSequence().toList().forEach { key ->
            if (opt(key)?.toString() == original.opt(key)?.toString()) remove(key)
        }
    }
}
internal fun scheduleIdentity(value: Any?): String {
    val id = value as? String
    if (id == null || !id.matches(Regex("[A-Za-z0-9_-]+"))) throw IllegalArgumentException("Invalid schedule identity")
    return id
}
internal fun nativeScheduleInput(job: JSONObject): String {
    val schedule=job.optJSONObject("schedule") ?: return job.string("schedule")
    return when(schedule.string("kind")) {
        "cron" -> schedule.string("expr", schedule.string("expression"))
        "once" -> schedule.string("run_at")
        "interval" -> schedule.optInt("minutes").takeIf { it > 0 }?.let { "every ${it}m" }.orEmpty()
        else -> schedule.string("expr", schedule.string("expression", schedule.string("display")))
    }
}
// Hermes refuses to run a job with a pause timestamp even if it is enabled. The legacy flag is used only without enabled or state.
internal fun schedulePaused(job: JSONObject): Boolean = when {
    scheduleEnded(job) -> false
    job.string("paused_at").isNotBlank() -> true
    job.has("enabled") || job.has("state") -> job.string("state") == "paused" || (job.has("enabled") && !job.optBoolean("enabled"))
    else -> job.optBoolean("paused")
}
/**
 * Idea 235: a run is live while Hermes names its `live_execution`, or while its newest run in the history has not ended. Hermes' job
 * rows never carry state "running" or "claimed" (its states are scheduled, paused, completed and error); those words stay for a
 * backend that does send them.
 */
internal fun scheduleRunLive(job: JSONObject, history: JSONObject? = null): Boolean =
    job.optJSONObject("live_execution") != null || job.string("state") in setOf("running", "claimed") || history?.rows("runs")?.any { it.optBoolean("is_active") } == true

internal fun scheduleGatewayNeedsAttention(job: JSONObject): Boolean = job.optDouble("scheduler_heartbeat_age_s", 0.0) > 120
/** Hermes retired the job: a one-time job that has run, or one that reached its repeat limit. */
internal fun scheduleEnded(job: JSONObject): Boolean = job.string("state") in setOf("completed", "finished")
/** A repeating job that has had its last run: "Every minute" beside "Not scheduled" would say both. */
internal fun scheduleRepeatsOver(job: JSONObject): Boolean = scheduleEnded(job) && job.optJSONObject("schedule")?.string("kind") in setOf("interval", "cron")
/** Hermes can keep a job's old time when the job no longer runs. */
internal fun scheduleNextRunAt(job: JSONObject): String =
    if (scheduleEnded(job) || schedulePaused(job)) "" else job.string("next_run_at")
// Hermes records other terminal statuses too (interrupted, blocked_config); it sets last_error on every failed run and clears it on success.
internal fun scheduleRunFailed(job: JSONObject): Boolean = job.string("last_status") in setOf("error", "failed", "delivery_failed") || job.string("last_error").isNotBlank()
// An ended job whose last run failed is Failed, not Completed, so it stays among the schedules that need a look.
internal fun scheduleState(job: JSONObject, history: JSONObject? = null): String = when {
    scheduleEnded(job) -> if (scheduleRunFailed(job)) "Failed" else "Completed"
    scheduleRunLive(job, history) -> "Running"
    schedulePaused(job) -> "Paused"
    scheduleRunFailed(job) || job.string("state") == "error" -> "Failed"
    scheduleGatewayNeedsAttention(job) -> "Waiting"
    scheduleNextRunAt(job).isNotBlank() -> "Waiting"
    else -> "Not confirmed"
}
/** How long the list is asked again for a run that came due. */
internal val ScheduleDueWatch: Duration = Duration.ofMinutes(30)
/**
 * The runs whose end the list has not shown yet, each with the time it came due (a run first seen live: [now]). Hermes moves
 * `next_run_at` on before it runs the job, so the time is kept in [open]; `last_run_at` closes it, because Hermes writes that at the end.
 */
internal fun openScheduleRuns(open: Map<String, Instant>, jobs: List<JSONObject>, now: Instant): Map<String, Instant> = buildMap {
    jobs.forEach { job ->
        val id = job.string("id")
        val next = scheduleInstant(scheduleNextRunAt(job))?.takeIf { it <= now }
        val due = next ?: open[id] ?: now.takeIf { scheduleRunLive(job) } ?: return@forEach
        if (scheduleInstant(job.string("last_run_at"))?.let { it >= due } != true) put(id, due)
    }
}
/** Why the last result could not be delivered (for example to a thread that was deleted), in one short line; blank when there is no such error. */
internal fun scheduleDeliveryError(job: JSONObject): String =
    if (job.string("last_status") == "delivery_failed") {
        scheduleDeliveryFailure(job.string("last_delivery_error"))?.line.orEmpty()
    } else ""
/** Hermes' own words for the schedule, from the structured schedule or the job: what a card falls back to when it cannot describe it itself. */
internal fun scheduleDisplay(job: JSONObject): String = job.optJSONObject("schedule")?.string("display").orEmpty().ifBlank { job.string("schedule_display") }.ifBlank { if (job.optJSONObject("schedule") == null) job.string("schedule") else "" }
/** A finished one-time job (or one at its repeat limit) whose run went well: it moves out of the active list into "Completed". */
internal fun scheduleCompleted(job: JSONObject): Boolean = scheduleState(job) == "Completed" &&
    (job.optJSONObject("schedule")?.string("kind") == "once" || job.optJSONObject("repeat")?.let { it.optInt("times") > 0 && it.optInt("completed") >= it.optInt("times") } == true)
/** The active schedules first, then the completed ones. */
internal fun splitSchedules(jobs: List<JSONObject>): Pair<List<JSONObject>, List<JSONObject>> = jobs.partition { !scheduleCompleted(it) }
private val callbackScript = Regex("(^|[/\\\\])beacon-callback-[^/\\\\]+\\.py$")
private val callbackName = Regex("^Beacon callback [0-9a-f]{16,}$")
/** A callback the plugin scheduled: a one-time script job named after a long hash, which the owner never sees. */
internal fun scheduleIsCallback(job: JSONObject): Boolean = callbackScript.containsMatchIn(job.string("script")) || callbackName.matches(job.string("name"))
private val proactiveMarker = Regex("^\\s*<!--\\s*BEACON_PROACTIVE_JOB:([A-Za-z0-9_-]+)\\s*-->")
/** The kind of a Beacon-managed background job (`watch_email`, `nightly_memory`), read from the marker its prompt starts with. */
internal fun proactiveKind(job: JSONObject): String? = proactiveMarker.find(job.string("prompt"))?.groupValues?.get(1)
/** Jobs the plugin keeps in shape: only their name is the owner's to change. */
internal fun scheduleNameOnly(job: JSONObject): Boolean = job.string("script").endsWith("beacon-checkups.py") || proactiveKind(job) != null
/** The names the plugin gives its two managed jobs; the card says them in the app's own words (the stored name is unchanged, and a name the owner chose is shown as it is). */
private val managedJobTitles = mapOf("Beacon: what needs you" to "What needs you", "Beacon proactive: Nightly memory upkeep" to "Memory tidy-up")
internal fun scheduleTitle(job: JSONObject, untitled: String, callback: String, text: (String) -> String = { it }): String =
    if (scheduleIsCallback(job)) callback else job.string("name").let { name -> managedJobTitles[name]?.takeIf { proactiveKind(job) != null }?.let(text) ?: name }.ifBlank { untitled }
/** Why a callback was scheduled, when the plugin says; blank otherwise. */
internal fun callbackReason(capabilities: JSONObject?, jobId: String): String = capabilities?.optJSONObject("callbacks")?.optJSONObject(jobId)?.string("reason").orEmpty().trim()
/** The plain-words line for each Beacon-managed job kind; scheduleBody's `text` translates it. */
private val proactiveDescriptions = mapOf("watch_email" to "Looks through your connected sources and lets you know when something needs you.", "nightly_memory" to "Tidies up what Beacon remembers about you.")
private val htmlComment = Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL)
/** What a card says about the task: a callback's reason, a Beacon-managed job's description, or the owner's own prompt without hidden comments. */
internal fun scheduleBody(job: JSONObject, reason: String, text: (String) -> String = { it }): String = when {
    scheduleIsCallback(job) -> reason
    scheduleNameOnly(job) -> text(proactiveDescriptions[proactiveKind(job)] ?: "Runs in the background for Beacon.")
    else -> job.string("prompt").replace(htmlComment, "").trim()
}
/** `phone:<id>` sends a job's result into that thread, through the Beacon plugin's phone delivery; `deliver` may list several targets. */
internal fun threadTarget(threadId: String) = "phone:$threadId"
/** Row 236: "origin" is the chat a schedule was made in; for one the phone added, that is the Beacon chat. */
internal fun scheduleDeliver(job: JSONObject): String {
    val deliver = job.string("deliver", "local")
    return if (deliver == "origin" && job.optJSONObject("origin")?.string("platform") == "phone") "phone" else deliver
}
internal fun deliversTo(job: JSONObject, target: String): Boolean = job.string("deliver").split(',').any { it.trim() == target }
private fun threadRow(threadId: String, title: String) = json("id" to threadTarget(threadId), "name" to title.ifBlank { "Untitled thread" }, "untitled" to title.isBlank(), "home_target_set" to true, "home_env_var" to null, "thread" to true)
/** The editor's "Deliver to" list: Hermes' own targets with the phone platform named Beacon chat, and each thread right after it. */
internal fun deliveryTargets(native: JSONObject, threads: List<JSONObject>): JSONObject {
    val own = native.rows("targets").map { if (it.string("id") == "phone") it.copy().put("name", "Beacon chat") else it }
    val at = own.indexOfFirst { it.string("id") == "phone" }.let { if (it < 0) own.size else it + 1 }
    val rows = threads.filter { it.string("id").isNotBlank() }.map { threadRow(it.string("id"), it.string("title")) }
    return native.copy().put("targets", JSONArray(own.take(at) + rows + own.drop(at)))
}
/** The thread's own entry, for a list that has not loaded it yet. */
internal fun withThreadTarget(targets: List<JSONObject>, threadId: String, title: String): List<JSONObject> {
    val id = threadTarget(threadId)
    if (targets.none { it.string("id") == id }) return targets + threadRow(threadId, title)
    // Hermes may not hold a new thread's title yet; the open thread's own name beats "Untitled thread".
    if (title.isBlank() || targets.none { it.string("id") == id && it.optBoolean("untitled") }) return targets
    return targets.map { if (it.string("id") == id && it.optBoolean("untitled")) threadRow(threadId, title) else it }
}
/** "origin" is the chat the [job] was asked for in; for one made without a chat Hermes takes its default chat, and with no such chat it only saves the result. */
internal fun deliveryNames(targets: List<JSONObject>, job: JSONObject? = null): Map<String, String> =
    mapOf("local" to "Save result in Beacon", "phone" to "Beacon chat", "origin" to when {
        job?.optJSONObject("origin") != null -> "Its chat"
        targets.isNotEmpty() && targets.none { ':' !in it.string("id") && it.string("id") != "local" && it.optBoolean("home_target_set") } -> "Save result in Beacon"
        else -> "Default chat"
    }) + targets.filter { it.string("id") != "local" }.associate { it.string("id") to it.string("name", it.string("id")) }
internal fun fixedWindowSchedule(body: JSONObject): String {
    val start = body.getInt("_start_hour")
    val end = body.getInt("_end_hour")
    val cadence = body.getInt("_every_hours")
    // The wording is what the owner reads: only messages that start with Enter, Choose or Use reach the form (safeLocalErrorText).
    require(start in 0..23 && end in 1..24 && start < end) { "Choose a start hour before the end hour." }
    require(cadence in 1..12) { "Choose a gap of 1 to 12 hours." }
    val last = if(body.optBoolean("_include_end")) end else end - 1
    require(last <= 23) { "Choose an end hour of 23 or earlier, or turn off Include the end hour." }
    return "0 $start-$last/$cadence * * *"
}
/** The `schedule` a submitted form body saves, built from its schedule fields; Hermes' own string when the owner changed nothing about it. */
internal fun formSchedule(d: JSONObject, now: java.time.LocalDateTime? = null): String {
    val state = scheduleStateFrom { key -> d.opt(key)?.takeUnless { it == JSONObject.NULL }?.toString().orEmpty() }
    return scheduleToSave(state, d.optJSONObject("_original")?.string("schedule").orEmpty(), runCatching { java.time.ZoneId.of(d.string("_timezone")) }.getOrNull(), now)
}
/** Hermes' own spellings of an interval or a delay ("every 2h", "30m", "in 2 hours"; cron/jobs.py `parse_duration`), which no clock moves. */
private val durationText = Regex("(every\\s+|in\\s+)?\\d*\\s*(m|mins?|minutes?|h|hrs?|hours?|d|days?)", RegexOption.IGNORE_CASE)
/** Whether a changed schedule reads its wall clock on the profile's zone, rather than its own or an interval. */
internal fun scheduleZoneCheckNeeded(d: JSONObject, schedule: String): Boolean =
    !d.optBoolean("_timezone_pinned") && schedule != d.optJSONObject("_original")?.string("schedule").orEmpty() &&
        !durationText.matches(schedule.trim())
/** Refuses only two known zones that differ: a zone either side does not know, or a read that failed, lets the save go through. */
internal fun requireCurrentScheduleZone(d: JSONObject, schedule: String, current: String) {
    if (!scheduleZoneCheckNeeded(d, schedule)) return
    val expected = d.string("_timezone")
    require(expected.isBlank() || current.isBlank() || expected == current) { "The time zone changed. Reopen this form to save." }
}
private val scheduleRunFields = listOf("id", "session_id", "title", "started_at", "ended_at", "end_reason", "is_active", "scheduler_owned")
/** What came of a run Hermes did not refuse. NOT_KNOWN: the request left the phone and nothing says whether the job ran. */
internal enum class ScheduleRun { STARTED, NOT_KNOWN, GONE }
/** The mark on the answer of "/api/crons/run" for [ScheduleRun.NOT_KNOWN]. */
internal const val SCHEDULE_RUN_NOT_KNOWN = "beacon_run_not_known"
internal const val SCHEDULE_EFFORT_NOT_SET = "beacon_effort_not_set"
internal class NativeSchedules(private val c: BeaconClient) {
    private suspend fun job(id: String): JSONObject? = call("/api/crons", emptyMap(), "GET", null).rows("jobs").singleOrNull { it.string("id") == id }
    /**
     * Run now, for the schedule screens and the notice alike. Hermes' trigger answers when the run has ended, not when it starts (its
     * cron router runs the job inside the request), so a long job sends no answer in a tap's time, and a 409 says another run or
     * scheduler holds the job. After either, the job list says whether it runs, and so it does after a 502, a 504 or Hermes' 503 for a
     * gateway that was reached and did not answer (web_server_cron.py `_run_cron_job_on_gateway`). It throws only for a run that did
     * not happen: Hermes refused it, or the request never left the phone. One that left and shows no run is NOT_KNOWN. [onSent] hears
     * that it left.
     */
    suspend fun run(id: String, authorized: () -> Boolean = { true }, onSent: () -> Unit = {}, answerMillis: Long = 8_000): ScheduleRun {
        val before = job(scheduleIdentity(id)) ?: return ScheduleRun.GONE
        check(authorized()) { "Sign in again." }
        var sent = false
        var refusal: ApiFailure? = null
        var lost: IOException? = null
        try {
            val answer = withTimeoutOrNull(answerMillis) {
                c.nativeRequest("/api/cron/jobs/$id/trigger", "POST", JSONObject(), mapOf("profile" to c.auth.profile), onBodyWritten = { sent = true; onSent() })
            }
            if (answer != null) return ScheduleRun.STARTED
        } catch (e: ApiFailure) {
            if (e.status == 404) return ScheduleRun.GONE
            val unanswered = e.status == 502 || e.status == 504 || e.status == 503 && "control_socket_no_answer" in e.message
            if (e.status == 409) refusal = e else if (!unanswered) throw e
        } catch (e: IOException) { lost = e }
        val now = try { job(id) } catch (e: IOException) { if (!sent) throw lost ?: e; return ScheduleRun.NOT_KNOWN }
        if (now != null && (now.optJSONObject("live_execution") != null || now.string("last_run_at") != before.string("last_run_at"))) return ScheduleRun.STARTED
        if (sent && (refusal == null || now == null)) return ScheduleRun.NOT_KNOWN
        throw refusal ?: lost ?: IOException("Couldn't finish. Try again.")
    }
    suspend fun call(path: String, q: Map<String,String>, method: String, body: JSONObject?): JSONObject {
        val d = body ?: JSONObject(q)
        if (path == "/api/crons/create" || path == "/api/crons/update") applyScheduleEffort(d, SCHEDULE_EFFORT_FIELD)
        if (path == "/api/crons/create" || path == "/api/crons/update" && (d.has("schedule") || d.has("_schedule_mode"))) {
            val schedule = formSchedule(d)
            // A wall clock is read on the profile's zone, so a changed one is saved only when that zone is still the one the form showed.
            // A form with no zone asks nothing, and a Hermes without the plugin or with one that hangs does not answer, so they save.
            if (scheduleZoneCheckNeeded(d, schedule) && d.string("_timezone").isNotBlank()) {
                val actual = try { withTimeoutOrNull(3_000) { c.nativeGet("/api/plugins/beacon/mobile/tasks/capabilities").string("timezone") }.orEmpty() }
                    catch (e: Exception) { if (e is CancellationException) throw e; "" }
                requireCurrentScheduleZone(d, schedule, actual)
            }
            d.put("schedule", schedule)
            require(!schedule.contains(Regex("(?i)every.*(?:to|random)"))) { "Choose one interval, such as every 2h." }
        }
        val profile = mapOf("profile" to c.auth.profile)
        // "/api/crons/all" is every profile's schedules, for the bots' page (row 370): Hermes lists them all when no profile is named.
        if (path == "/api/crons" || path == "/api/crons/all") { val result = c.nativeGet("/api/cron/jobs", if (path == "/api/crons") profile else emptyMap()); return result.put("jobs", result.optJSONArray("items") ?: result.optJSONArray("jobs") ?: JSONArray()) }
        if (path == "/api/crons/delivery-options") {
            val native = c.nativeGet("/api/cron/delivery-targets", profile)
            // Threads come from the optional plugin; without it the editor offers Hermes' own targets.
            val threads = try { c.nativeGet("/api/plugins/beacon/mobile/threads").rows("threads") } catch (e: Exception) { if (e is CancellationException) throw e; emptyList<JSONObject>() }
            return deliveryTargets(native, threads)
        }
        if (path == "/api/crons/create") {
            val created = c.nativeGet("/api/cron/jobs", profile, "POST", scheduleCreatePayload(d))
            val effort = d.string("reasoning_effort").trim()
            if (effort.isBlank()) return created
            val id = scheduleCreatedId(created)
            // Hermes has made the schedule by now: a level it did not take must not read as a failed Create, or a second one gets made.
            return try { c.nativeGet("/api/cron/jobs/$id", profile, "PUT", json("updates" to json("reasoning_effort" to effort))) }
            catch (e: Exception) { if (e is CancellationException) throw e; created.put(SCHEDULE_EFFORT_NOT_SET, true) }
        }
        val id = scheduleIdentity(d.opt("job_id"))
        val action = path.substringAfterLast('/')
        if (action == "run") return when (run(id)) {
            ScheduleRun.STARTED -> JSONObject()
            ScheduleRun.NOT_KNOWN -> json(SCHEDULE_RUN_NOT_KNOWN to true)
            ScheduleRun.GONE -> throw ApiFailure(404, "Job not found")
        }
        // 235: "stop" ends the live run and leaves the schedule alone (Hermes' own POST /api/cron/jobs/{id}/cancel).
        val suffix = when(action) { "pause", "resume" -> "/$action"; "stop" -> "/cancel"; "history" -> "/runs"; "status", "update", "delete" -> ""; else -> throw ApiFailure(501,"Open a native result conversation from task history") }
        val verb = when(action) { "delete" -> "DELETE"; "update" -> "PUT"; "status", "history" -> "GET"; else -> "POST" }
        val updates = scheduleUpdates(d)
        val query = if (action == "history") profile + q.filterKeys { it == "limit" } else profile
        val answer = c.nativeGet("/api/cron/jobs/$id$suffix", query, verb, if(action == "update") json("updates" to updates) else if(verb == "POST") JSONObject() else null)
        // A run row is a whole session row: only what the runs show is kept, so a hundred of them stay small on the phone.
        if (action == "history") answer.put("runs", JSONArray(answer.rows("runs").map { run -> JSONObject().apply { scheduleRunFields.forEach { if (run.has(it)) put(it, run.opt(it)) }
            // Only a run with no chat of its own carries its output here; an agent run's preview is the prompt.
            if (run.string("id").startsWith("cron_output:")) put("preview", run.string("preview").takeLast(dev.hermes.android.ui.JOB_OUTPUT_CHARS)) } }))
        return answer
    }
}
