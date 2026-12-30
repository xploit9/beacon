package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.core.Scope
import dev.hermes.android.core.historyRowContent
import dev.hermes.android.core.isSteeringText
import dev.hermes.android.core.messageContentText
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.failureWords
import dev.hermes.android.data.looksLikeScheduleNotice
import dev.hermes.android.data.nativeSessionFlag
import dev.hermes.android.data.queueFits
import dev.hermes.android.data.readHistoryMessages
import dev.hermes.android.data.readHistoryMessagesPath
import dev.hermes.android.data.scheduleFailure
import dev.hermes.android.tasks.scheduleEnded
import dev.hermes.android.tasks.scheduleRunLive
import org.json.JSONObject

/** Row 23: what the jobs list is drawn from, `{chats, outputs: {chat of a run: what it said last}, read_at, _loading, _error}`; the schedules and their runs keep the keys the Schedules page uses. */
internal const val JOBS_KEY = "jobs"
/** A chat's running job is believed for this long after this phone last saw it. */
internal const val JOB_SIGHTING_SECONDS = 60L
/** The same while Hermes is still being asked. */
private const val JOB_LAST_WORD_SECONDS = 60 * 60L
private const val JOB_DAY_SECONDS = 24 * 60 * 60L

/** One job of a chat, or one run of a schedule. Times are epoch seconds, 0 when not known. [session] is the chat a schedule's run made. */
internal data class JobRun(
    val id: String, val title: String, val status: String, val startedAt: Long, val endedAt: Long, val output: String = "",
    val turnMark: String = "", val session: String = "",
) {
    val running get() = status == "Running" || status == "Queued"
    val tick get() = when (status) { "Completed" -> RunTick.Ok; "Failed" -> RunTick.Failed; "Running", "Queued" -> RunTick.Running; else -> RunTick.Skipped }
    val lastLine get() = output.lineSequence().lastOrNull { it.isNotBlank() }?.trim().orEmpty()
}

/** A schedule lane's collapsed line: Hermes' notice becomes its short kind, while every other job keeps its last line. */
internal fun scheduleRunLine(lane: JobLane, run: JobRun, translate: (String) -> String = { it }): String {
    val failure = lane.schedule?.let { scheduleFailure(run.output, it.string("name")) }
    if (failure != null) return failureWords(failure, translate)
    val cron = looksLikeScheduleNotice(run.output) || previewCronName(run.output).isNotBlank()
    return if (cron) chatPreviewText(run.output, translate).ifBlank { run.lastLine } else run.lastLine
}

/** The jobs of one chat ([session]) or of one [schedule], the latest first. */
internal data class JobLane(val key: String, val profile: String, val title: String, val runs: List<JobRun>, val session: String = "", val schedule: JSONObject? = null)

/**
 * The lanes of [chats] (the phone's kept jobs) and of [schedules] (a profile's list, the runs of each from [history]), the lane with the latest job first, seven days
 * back. A running job nobody can vouch for now ([online] false, or not seen for a minute) says so instead of running for ever; while Hermes is
 * still being asked ([reading]) it keeps its last word of the past hour. [outputs] is what the chats of the schedules' runs said last.
 */
internal fun jobLanes(
    chats: List<JSONObject>, schedules: Map<String, JSONObject>, history: (String) -> JSONObject?, now: Long, online: Boolean,
    chatTitle: (JSONObject) -> String, scheduleTitle: (JSONObject) -> String, outputs: JSONObject? = null, reading: Boolean = false,
): List<JobLane> {
    val oldest = now - JOB_KEPT_SECONDS
    val lanes = chats.map { chat ->
        JobLane("chat:${chat.string("profile")}:${chat.string("session")}", chat.string("profile"), chatTitle(chat), chat.rows("jobs").filter { jobTime(it) >= oldest }.map { job ->
            val seen = online && now - job.optLong("seen_at") <= if (reading) JOB_LAST_WORD_SECONDS else JOB_SIGHTING_SECONDS
            val status = job.string("status").let { if (it in setOf("Running", "Queued") && !seen) "Status unknown" else it }
            JobRun(job.string("id"), job.string("title"), status, job.optLong("started_at").takeIf { it > 0 } ?: jobTime(job), job.optLong("ended_at"),
                job.string("output"), job.string("turn_admission_id"))
        }, session = chat.string("session"))
    } + schedules.flatMap { (profile, listed) -> listed.rows("jobs").map { job ->
        // An answer of the past hour, unless Hermes has failed to give a newer one since.
        fun answered(record: JSONObject) = online && !record.has("_error") && now - record.optLong("_cached_at", now * 1000) / 1000 <= JOB_LAST_WORD_SECONDS
        val record = history(job.string("id"))
        val runs = record?.rows("runs").orEmpty().mapNotNull { run -> scheduleJobRun(run, answered(listed) && answered(checkNotNull(record))) }
            .map { if (it.session.isBlank()) it else it.copy(output = outputs?.string(it.session).orEmpty()) }
        val live = job.optJSONObject("live_execution")?.takeIf { runs.none { it.running || it.status == "Status unknown" } }?.let {
            JobRun("live:${job.string("id")}", "", if (answered(listed)) "Running" else "Status unknown", scheduleInstant(it.string("started_at").ifBlank { it.string("claimed_at") })?.epochSecond ?: now, 0L)
        }
        JobLane("schedule:$profile:${job.string("id")}", profile, scheduleTitle(job), (listOfNotNull(live) + runs).filter { it.running || it.startedAt >= oldest }, schedule = job)
    } }
    return lanes.filter { it.runs.isNotEmpty() }.map { lane -> lane.copy(runs = lane.runs.distinctBy { it.id }.sortedByDescending { it.startedAt }) }.sortedByDescending { it.runs.first().startedAt }
}

/** Whether [job] has a run the list can show, so nothing is asked about the others. */
internal fun scheduleRanLately(job: JSONObject, now: Long): Boolean =
    job.optJSONObject("live_execution") != null || (scheduleInstant(job.string("last_run_at"))?.epochSecond ?: 0L) >= now - JOB_KEPT_SECONDS

/** The chat of a schedule's latest run once it has ended, blank for a run without one: its last words belong on the closed row. */
internal fun lastRunChat(history: JSONObject): String =
    history.rows("runs").mapNotNull { scheduleJobRun(it, online = true) }.maxByOrNull { it.startedAt }?.takeUnless { it.running }?.session.orEmpty()

private fun scheduleJobRun(run: JSONObject, online: Boolean): JobRun? {
    val started = ribbonRunTime(run)?.epochSecond ?: return null
    val status = when (scheduleRunTick(run)) {
        RunTick.Ok -> "Completed"
        RunTick.Failed -> "Failed"
        RunTick.Running -> if (online) "Running" else "Status unknown"
        RunTick.Skipped -> if (run.string("title").startsWith("CANCELLED")) "Cancelled" else "Ended"
    }
    val id = run.string("id")
    // Hermes gives a run without a chat of its own (script-only) an id of this form; its preview is what the run wrote.
    val written = id.startsWith("cron_output:")
    return JobRun(id, "", status, started, run.optLong("ended_at"), if (written) run.string("preview") else "", session = if (written) "" else run.string("session_id", id))
}

/** Whether the row can offer "Run again" at all; a chat's job also needs the message that started it ([readJobDetail]). [profile] is the signed-in one. */
internal fun jobCanRunAgain(lane: JobLane, run: JobRun, online: Boolean, profile: String): Boolean =
    online && !run.running && run.status != "Status unknown" && historyProfileKey(lane.profile) == historyProfileKey(profile) &&
        lane.schedule.let { it == null || !scheduleRunLive(it) && !scheduleEnded(it) }

/** A job's place in the last 24 hours, 0 (a day ago) to 1 ([now]). */
internal data class JobSpan(val from: Float, val to: Float, val tick: RunTick)

/** The last 24 hours and not the calendar day, so neither midnight nor a clock change moves or cuts a job. The oldest first. */
internal fun jobSpans(runs: List<JobRun>, now: Long): List<JobSpan> = runs.mapNotNull { run ->
    val end = if (run.running) now else maxOf(run.endedAt, run.startedAt)
    if (run.startedAt <= 0 || end < now - JOB_DAY_SECONDS) return@mapNotNull null
    fun at(time: Long) = ((time - (now - JOB_DAY_SECONDS)).toFloat() / JOB_DAY_SECONDS).coerceIn(0f, 1f)
    JobSpan(at(run.startedAt), at(end), run.tick)
}.sortedBy { it.from }

/** The prompt a job came from: the chat's last one before it started. Hermes' prompts carry parts of a second, a job's start does not. */
internal fun startingPrompt(entries: List<JSONObject>, startedAt: Long): JSONObject? =
    entries.lastOrNull { it.optDouble("timestamp", Double.MAX_VALUE) < startedAt + 1 }

/** What an opened row adds. [message] is what started the job, blank when it is not known; [repeatable] when sending those words is the same request. */
internal data class JobDetail(val output: String = "", val message: String = "", val repeatable: Boolean = false)

/** The message as the owner wrote it; blank for a row that is not his. It is repeatable when its words are all Hermes was given: no file, no steering, no command or note behind them. */
internal fun startingMessage(row: JSONObject, turnMark: String): JobDetail {
    val message = Message.from(row, 0)
    val mark = row.string("platform_message_id")
    if (message.role != "user" || message.text.isBlank() || turnMark.isNotBlank() && mark.isNotBlank() && mark != turnMark) return JobDetail()
    return JobDetail(message = message.text, repeatable = message.displayKind.isBlank() && message.attachments.isEmpty() && message.media.isEmpty() && !isSteeringText(message.text) &&
        messageContentText("user", row.opt("content")).trim() == message.text.trim())
}

/** Reads the message that started [run] in the chat [session] of [client]'s profile. A 404 for the chat itself says it is gone and is thrown. */
internal suspend fun readJobDetail(client: BeaconClient, session: String, run: JobRun): JobDetail {
    val profile = mapOf("profile" to client.scope.profile)
    val chat = client.nativeGet("/api/sessions/$session", profile)
    if (run.startedAt <= 0) return JobDetail()
    return try { readStartingMessage(client, session, run, open = !nativeSessionFlag(chat, "archived") && !nativeSessionFlag(chat, "hidden")) }
        // An older Hermes without the list of prompts, or a message taken back since: the chat is there, its message is not.
        catch (error: ApiFailure) { if (error.status == 404) JobDetail() else throw error }
}

/**
 * Whether the prompt that heads [rows] surely started [run]: Hermes marked the job with it, or no other user row, also of a turn Hermes began itself, lies between the two.
 * shortcut: a job more than one page of rows after its prompt ([more]) is not sure, read the next page when that is missed.
 */
private fun surelyStarted(rows: List<JSONObject>, run: JobRun, more: Boolean): Boolean {
    fun before(row: JSONObject) = row.optDouble("timestamp", 0.0) < run.startedAt + 1
    return run.turnMark.isNotBlank() && rows.first().string("platform_message_id") == run.turnMark ||
        rows.drop(1).none { it.string("role") == "user" && before(it) } && !(more && before(rows.last()))
}

private suspend fun readStartingMessage(client: BeaconClient, session: String, run: JobRun, open: Boolean): JobDetail {
    val profile = mapOf("profile" to client.scope.profile)
    var entry: JSONObject? = null
    var after = 0L
    while (true) {
        val page = client.nativeGet("/api/sessions/$session/timeline", profile + mapOf("limit" to "500", "after_row_id" to "$after"))
        val entries = page.rows("entries")
        entry = startingPrompt(entries, run.startedAt) ?: entry
        val next = page.optJSONObject("pagination")?.takeIf { it.optBoolean("has_more") }?.optLong("next_cursor") ?: 0L
        // The prompts come oldest first: a page that already reaches past the job's start is the last one needed.
        if (next <= after || entries.isEmpty() || startingPrompt(entries, run.startedAt) !== entries.last()) break
        after = next
    }
    val row = entry?.optLong("row_id")?.takeIf { it > 0 } ?: return JobDetail()
    val page = readHistoryMessagesPath(client, "/api/sessions/$session/messages/around", profile + mapOf("row_id" to "$row", "limit" to "120"))
    val rows = page.rows("messages")
    if (rows.isEmpty() || !surelyStarted(rows, run, more = page.optJSONObject("pagination")?.optBoolean("has_newer") == true)) return JobDetail()
    val detail = startingMessage(rows.first(), run.turnMark)
    return detail.copy(repeatable = detail.repeatable && open && queueFits(client.scope.session(session), detail.message))
}

/** Asks Hermes about the running work kept of [chat] and keeps the answer in the jobs. The chat's own panel, which still shows ended helpers, is not touched. */
internal suspend fun refreshChatJobs(client: BeaconClient, store: BackgroundActivityStore, chat: Scope, current: () -> Boolean) {
    val previous = store.read(chat)?.activity ?: BackgroundActivitySummary()
    val seen = fetchBackgroundActivity(client, chat.profile, chat.session, cacheAnswer = false, previous = previous)
    if (seen.available) store.write(chat, BackgroundActivitySnapshot(chat.key, System.currentTimeMillis(), reconcileBackgroundActivity(previous, seen)), current = current)
}

/** The last thing a schedule's run said in its own chat. */
internal suspend fun readRunOutput(client: BeaconClient, session: String): String =
    readHistoryMessages(client, session, mapOf("profile" to client.scope.profile, "order" to "latest", "limit" to "20", "offset" to "0", "inline_images" to "false")).rows("messages")
        .lastOrNull { it.string("role") == "assistant" && it.string("display_kind") != "hidden" && messageContentText("assistant", historyRowContent(it)).isNotBlank() }
        ?.let { messageContentText("assistant", historyRowContent(it)).trim().takeLast(JOB_OUTPUT_CHARS) }.orEmpty()
