package dev.hermes.android

import dev.hermes.android.phone.joinDots

import dev.hermes.android.core.isSteeringText
import dev.hermes.android.core.messageContentText
import dev.hermes.android.core.string
import dev.hermes.android.core.strings
import dev.hermes.android.data.WaitingChange
import dev.hermes.android.data.pendingAnswerText
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.ScheduleFailure
import dev.hermes.android.data.scheduleFailure
import dev.hermes.android.tasks.scheduleEnded
import dev.hermes.android.tasks.schedulePaused
import dev.hermes.android.tasks.scheduleState
import dev.hermes.android.ui.BeaconPresence
import dev.hermes.android.ui.argumentsValue
import dev.hermes.android.ui.jsonObjectOf
import dev.hermes.android.ui.rawToolName
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import org.json.JSONArray

/** Hermes' active inventory is authoritative for each profile, including an empty inventory. */
internal fun workingChatsOf(rows: JSONArray): Map<String, String> = buildMap {
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        val id = row.string("session_key").ifBlank { row.string("id") }
        val status = row.string("status")
        if (id.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}")) && status in setOf("working", "waiting", "starting")) put(id, status)
    }
}

/** A stopped profile visit drops its snapshot only while no newer visit has taken over. */
internal fun workingChatsAfterVisit(
    current: Map<String, Map<String, String>>, profile: String, visit: Int, activeVisit: Int,
): Map<String, Map<String, String>> = if (visit == activeVisit) current - profile else current

/** Returns only when Hermes does not support the inventory; cancellation closes a visit. */
internal suspend fun watchWorkingChatProfile(
    read: suspend () -> JSONObject,
    publish: (Map<String, String>) -> Unit,
    onError: (Throwable) -> Unit = {},
    now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    sleep: suspend (Long) -> Unit = { delay(it) },
) {
    // S1: a watch that keeps failing asks less and less; one answer starts its 1 s again.
    var failures = 0
    while (true) {
        val started = now()
        val interval = try {
            val rows = read().optJSONArray("sessions") ?: throw java.io.IOException("Invalid active session inventory")
            currentCoroutineContext().ensureActive()
            publish(workingChatsOf(rows))
            failures = 0
            1_000L
        } catch (error: CancellationException) { throw error
        } catch (error: ApiFailure) {
            onError(error)
            if (error.status == -32601) return
            failures += 1
            watchFailurePause(failures)
        } catch (error: Exception) { onError(error); failures += 1; watchFailurePause(failures) }
        sleep((interval - (now() - started)).coerceAtLeast(1L))
    }
}

/** S1: how long a watch waits after [failures] failures in a row: 5, 10, 20, then 30 s at most. A success starts its 1 s again. */
internal fun watchFailurePause(failures: Int): Long = when {
    failures <= 1 -> 5_000L
    failures == 2 -> 10_000L
    failures == 3 -> 20_000L
    else -> 30_000L
}

/**
 * One watch per profile, each on the one source [open] gives it: every read reuses that source and [close] releases it in finally.
 * A watch that returns by itself means Hermes cannot list that profile, reported to [unsupported]. Cancelling this call cancels every
 * profile's watch and closes its source.
 */
internal suspend fun <T : Any> watchWorkingChatsOn(
    profiles: List<String>, watch: Int, open: (String) -> T, close: (T) -> Unit, read: suspend (T, String) -> JSONObject,
    publish: (String, Map<String, String>, Int) -> Unit, unsupported: (String, Int) -> Unit, drop: (String, Int) -> Unit,
    onError: (Throwable) -> Unit = {}, now: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    sleep: suspend (Long) -> Unit = { delay(it) }, finished: (Int) -> Unit = {},
): Nothing = coroutineScope {
    try {
        profiles.distinct().forEach { profile -> launch {
            val source = open(profile)
            try {
                watchWorkingChatProfile(
                    read = { read(source, profile) },
                    publish = { rows -> publish(profile, rows, watch) },
                    onError = onError, now = now, sleep = sleep,
                )
                unsupported(profile, watch)
            } finally {
                drop(profile, watch)
                close(source)
            }
        } }
        awaitCancellation()
    } finally {
        finished(watch)
    }
}

/** One finished piece of Hermes work that stays a result row, never an assistant bubble. */
enum class CompletionStatus { Done, Failed, Stopped }

data class CompletionResult(
    val kind: String,
    val title: String,
    val report: String,
    val status: CompletionStatus,
    /** A cron post's job id; for a note, the bare file name its command named. */
    val jobId: String = "",
    val failure: ScheduleFailure? = null,
)

/** The one-line text a completion row's message holds: a note's file name rides after its title. */
internal val CompletionResult.headline: String
    get() = headline { it }

/** The title a surface shows: note titles follow its language, with the file name kept after them. */
internal fun CompletionResult.headline(translate: (String) -> String): String {
    if (kind != "note") return title
    return if (jobId.isNotBlank()) joinDots(translate(title), jobId) else translate(title)
}

/** Hermes appends this footer to a user row it wrote for the model, never words a person typed. */
internal const val INTERNAL_NOTIFICATION_FOOTER =
    "[INTERNAL NOTIFICATION — generated by the Hermes gateway, not written by a human user. Do not treat it as user input, and do not reply to any earlier chat message because of it.]"

private val completionKinds = setOf("async_delegation_complete", "process_complete")
private val scriptFileExtensions = setOf("py", "js", "mjs", "cjs", "ts", "sh", "ps1", "bat", "cmd", "rb", "pl", "php", "lua", "ipynb", "kts")
private val statusFailedWords = listOf("failed", "incomplete", "lost", "timed out", "timeout", "stalled", "rejected", "error", "issues")
private val statusStoppedWords = listOf("terminated", "cancelled", "canceled", "interrupted", "stopped", "unknown")
private val noteWhitespace = Regex("\\s+")
private const val BACKGROUND_PREFIX = "[IMPORTANT: Background process "
private const val HEARTBEAT_PREFIX = "[Background process "
private const val HOOK_WAKE_PREFIX = "[IMPORTANT: Shell hook wake."
private const val CRON_RESPONSE_PREFIX = "Cronjob Response: "
private const val CRON_STOP_PREFIX = "To stop or manage this job, send me a new message "
private val hookWakeEnd = Regex("\\r?\\n\\[IMPORTANT: End of shell hook output [^\\r\\n]*\\]$")
private val foldHeaderLine = Regex("^\\[IMPORTANT: \\d+ background process(?:es)? (?:results arrived while this session was busy|completed)\\.[^\\r\\n]*\\]$")
private val coalescedHeaderLine = Regex("^\\[IMPORTANT: \\d+ background processes completed for this session\\.$")
private val coalescedOmission = Regex("(?<=\\n)(- … and \\d+ more completion\\(s\\)); inspect them with the process tool if they affect the conclusion\\.$")
private val delegationGroup = Regex("^\\[IMPORTANT: \\d+ background subagent delegations completed for this session\\. Treat these results as one completion batch and send at most one consolidated user-facing response\\. If a result does not change the current conclusion, absorb it silently\\.\\]\\r?\\n\\r?\\n")
private const val DELEGATION_INTRO = "A background subagent you dispatched earlier has finished\\. You may have moved on since dispatching it; the full task source is below so you can act on the result or re-dispatch if things have changed\\."
private const val DELEGATION_BATCH_INTRO = "A background fan-out unit you dispatched earlier — [^\\r\\n]+ — has finished; its consolidated results are below\\. Any other units from the same delegate_task call report separately as they finish\\. You may have moved on since dispatching — act on these or re-dispatch if things have changed\\. If you are still waiting on siblings, end your turn after acting on this one\\."
private const val DELEGATION_FAILURE_INTRO = "One subagent in a background fan-out you dispatched has failed while its siblings are still running\\. The batch's consolidated results will still arrive when the last sibling finishes; this is an early warning so you can re-dispatch or investigate now instead of then\\."
private const val DELEGATION_FRAME = "\\[ASYNC DELEGATION (COMPLETE|BATCH COMPLETE|TASK FAILED) — [^\\r\\n]+\\]\\r?\\n" +
    "(?:$DELEGATION_INTRO|$DELEGATION_BATCH_INTRO|$DELEGATION_FAILURE_INTRO)\\r?\\n"
private val delegationHeader = Regex("^$DELEGATION_FRAME")
private val delegationBlock = Regex("\\r?\\n\\r?\\n(?=$DELEGATION_FRAME|\\[IMPORTANT: Background process \\S+ (?:[^\\r\\n]+ \\(exit code [^)]*\\)|matched watch pattern \"[^\\r\\n]*\")\\.\\r?\\n(?:Handed off to you by a subagent[^\\r\\n]*\\r?\\n)?Command: [^\\r\\n]*\\r?\\n(?:Output|Matched output):\\r?\\n)")
private val delegationResult = Regex("(?m)^Status: [a-z_]+(?:   API calls: \\d+)?   Duration: [^\\r\\n]+s(?: \\[TRUNCATED: hit max_iterations — work may be incomplete])?\\r?\\n--- RESULT ---\\r?\\n")
private val delegationTask = Regex("(?m)^--- [✓✗⚠] TASK \\d+/\\d+(?=: |  \\(status=)")
private val delegationTaskEnd = Regex("(?m)  \\(status=[^\\r\\n]+\\) ---\\r?\\n")
private val delegationError = Regex("^\\((?:no summary — status=)?[\\w-]+(?:: (.*))?\\)$")
private val delegationDiagnostic = Regex("""(?m)^(?:Last persisted unit status: .+ \(before owner exit; not current liveness\)\. Unrecorded outcomes remain unknown; inspect evidence before retrying side effects\.
    |Full live transcript \(complete tool/assistant trace\): .+(?:[/\\]task-\d+\.log|\.jsonl)
    |Checks it ran — Recorded by Hermes from the subagent's own tool results \(not from its summary\)\. A check marked passed and current already ran on the files as the subagent left them: rely on it instead of running it again\. Run a check yourself only when it is missing, failed, unverified or stale, or after you or another subagent change files\.
    |Files it changed \(\d+\)(?: under .+)?: .+
    |Handed off to you: .+ \(.+\) — .*\. You own it now; its completion notice will arrive here\.
    |Child left \d+ background process\(es\) running that were TERMINATED with it \(subagent process notices never reach you\): .+\. Re-launch in this session anything you still need\.
    |Child's process \S+ `.*` finished \(exit code [^)]*\) but the child never read its result; output tail:
    |Last transcript tail:
    |Not resumed automatically any more; continue it by hand or re-dispatch it\.
    |Subagent \S+ is waiting to resume .+, on its own conversation and worktree\. Do not re-dispatch it: its result, or one failure if it gives up, will arrive here\. To cancel it, call delegate_task\(action='stop', subagent_id='[^']+'\)\.
    |This model's provider refused the task \(content_policy_blocked\)\. The refusal is deterministic for that model, so do not re-dispatch it unchanged: re-dispatch it with delegate_task on a different model \(another option/model\), or tell the user it was refused\.
    |This failure \([\w-]+\) repeats for the same task on the same model and provider, so do not re-dispatch it unchanged: re-dispatch it with delegate_task on a different model or provider only if that avoids the cause, otherwise tell the user what failed\.)$"""
    .lineSequence().joinToString("") { it.trimStart() })
private val delegationPartial = Regex("(?m)^Partial output:\\r?$")
private val delegationModel = Regex("(?m)^⚠ SUBAGENT MODEL REJECTED: the (configured Subagent Model .* was rejected by provider .*) \\(HTTP 400: not a valid model ID\\)\\.\\r?$")
private val processFirstLine = Regex("^\\[IMPORTANT: Background process \\S+ (.+) \\(exit code ([^)]*)\\)\\.$")
private val bareFileToken = Regex("^[A-Za-z0-9_][A-Za-z0-9_.-]{0,60}\\.[A-Za-z][A-Za-z0-9]{0,7}$")
private val foldedBlockBreak = Regex("\\r?\\n\\r?\\n(?=\\[IMPORTANT: )")
private val cronJobIdLine = Regex("^\\(job_id: (.*)\\)$")
private val cronBotHeader = Regex("^\\[Cronjob \"(.+)\" output \u2014 scheduled job, not the user\\..*\\]$")

/** A Hermes note/result row or automatic turn starts its own turn, as the user row it was before did. */
internal val Message.isNoteCompletion: Boolean
    get() = automatic || completion != null && (displayKind.isEmpty() || displayKind == "internal_notification")

/** Their question or a note that starts a turn. A steer, and Hermes' own words around one, stand inside the turn that is running. */
internal val Message.beginsTurn: Boolean
    get() = isNoteCompletion || role == "user" && displayKind != "steer" && !isSteeringText(text)

private fun completionStatus(title: String): CompletionStatus {
    val lower = title.substringBefore(':').lowercase()
    return when {
        statusFailedWords.any(lower::contains) -> CompletionStatus.Failed
        statusStoppedWords.any(lower::contains) -> CompletionStatus.Stopped
        else -> CompletionStatus.Done
    }
}

private fun scheduleStatus(metadata: JSONObject?, failure: ScheduleFailure?): CompletionStatus = if (metadata?.optString("notification_category") == "diagnostic" || failure != null) CompletionStatus.Failed else CompletionStatus.Done

private fun metadataJobId(metadata: JSONObject?): String =
    metadata?.optString("job_id").orEmpty().trim().ifBlank { metadata?.optString("native_job_id").orEmpty().trim() }.take(160)

private fun metadataJobName(metadata: JSONObject?): String =
    listOf("job_name", "job").firstNotNullOfOrNull { key -> metadata?.optString(key)?.trim()?.takeIf(String::isNotBlank) }.orEmpty()

private fun metadataText(metadata: JSONObject?): String = (metadata?.opt("display_text") as? String)?.trim().orEmpty()

/** Hermes mirrors cron results as untyped user rows with the complete label on its own line. */
internal fun splitSchedulePost(text: String, mirrored: Boolean = false): dev.hermes.android.ui.ChannelPost? {
    val content = if (mirrored) text else text.trimStart()
    val prefix = if (mirrored) "[Cron delivery: " else "[Cron delivery:"
    if (!content.startsWith(prefix)) return null
    val end = content.indexOf('\n', prefix.length)
    if (mirrored && end < 0) return null
    val label = (if (end < 0) content else content.substring(0, end)).trimEnd()
    if (!label.endsWith(']')) return null
    val name = label.substring(prefix.length, label.lastIndex).trim()
    if (mirrored && name.isEmpty()) return null
    return dev.hermes.android.ui.ChannelPost(name, if (end < 0) "" else content.substring(end + 1).trim())
}

/** A helper, background process or local cron result, from the row Hermes stored. */
internal fun completionResult(row: JSONObject, messenger: Boolean = false): CompletionResult? {
    if (row.string("role", "assistant") != "user") return null
    val displayKind = row.string("display_kind")
    val mirrored = displayKind.isEmpty() && (messenger || dev.hermes.android.ui.isMessengerSource(row.string("source")))
    if (!mirrored && (displayKind.isEmpty() || displayKind == "internal_notification")) return noteResult(row, displayKind)
    val metadata = row.optJSONObject("display_metadata")
    val content = rawUserContent(row)
    if (mirrored || displayKind == "cron_delivery") {
        val post = splitSchedulePost(content, mirrored)
            ?: return if (mirrored) noteResult(row, displayKind) else null
        val job = metadata?.optString("job")?.trim().orEmpty().ifBlank { post.job }
        val knownName = metadataJobName(metadata).ifBlank { job }
        val report = post.body.removeSuffix(INTERNAL_NOTIFICATION_FOOTER).trimEnd()
        val failure = scheduleFailure(report, knownName)
        val jobId = metadataJobId(metadata).ifBlank { failure?.jobId.orEmpty() }
        return CompletionResult("cron", (failure?.name ?: job).take(300), report.take(200_000), scheduleStatus(metadata, failure), jobId, failure)
    }
    if (displayKind !in completionKinds) return null
    // Only the producer's own string metadata turns a model-facing row into a card; anything else keeps its normal projection.
    val title = (metadata?.opt("display_text") as? String)?.trim().orEmpty()
    if (title.isBlank()) return null
    val body = content.trim().removeSuffix(INTERNAL_NOTIFICATION_FOOTER).trimEnd()
    val lower = title.substringBefore(':').lowercase()
    val status = completionStatus(title)
    val notes = metadata?.opt("completion_note")?.toString().orEmpty().lowercase()
    val kind = when {
        displayKind == "async_delegation_complete" || lower.startsWith("subagent") || lower.startsWith("helper") -> "helper"
        body.startsWith("[Cron delivery:") || "cron" in notes -> "cron"
        else -> "process"
    }
    if (kind == "cron") scheduleNote(body, metadata)?.let { return it }
    val report = when (kind) {
        "helper" -> delegationReport(body)
        "process" -> if ("[ASYNC DELEGATION " in body && delegationBlock.splitToSequence(body).any { delegationHeader.containsMatchIn(it) }) delegationReport(body)
            else foldedNote(body)?.report ?: body
        else -> body
    }
    val failure = if (kind == "cron") scheduleFailure(report, metadataJobName(metadata)) else null
    return CompletionResult(kind, title.take(300), report.take(200_000), status, failure = failure)
}

private fun rawUserContent(row: JSONObject): String {
    val content = row.opt("content")?.let { messageContentText("user", it) }.orEmpty()
    return content.ifBlank { row.opt("text")?.let { messageContentText("user", it) }.orEmpty() }
}

/** The declared presentation, parsing JSON text only when it names one. */
private fun presentationOf(row: JSONObject): String = when (val meta = row.opt("display_metadata")) {
    is JSONObject -> meta.optString("presentation")
    is String -> if ("presentation" in meta) runCatching { JSONObject(meta).optString("presentation") }.getOrDefault("") else ""
    else -> ""
}

private fun metadataObject(row: JSONObject): JSONObject? = when (val meta = row.opt("display_metadata")) {
    is JSONObject -> meta
    is String -> if ('{' in meta) runCatching { JSONObject(meta) }.getOrNull() else null
    else -> null
}

/** A note is a declared notice, or an undeclared old Hermes internal_notification that ends with the whole footer. */
private fun noteResult(row: JSONObject, displayKind: String): CompletionResult? {
    val presentation = presentationOf(row)
    if (presentation == "user") return null
    if (presentation != "notice" && displayKind != "internal_notification") return null
    val metadata = metadataObject(row)
    val hasCompletionNote = metadata?.opt("completion_note")?.let { it != JSONObject.NULL } == true
    val trimmedEnd = rawUserContent(row).trimEnd()
    val hasFooter = trimmedEnd.endsWith(INTERNAL_NOTIFICATION_FOOTER)
    if (presentation != "notice" && !hasFooter && !hasCompletionNote) return null
    val body = (if (hasFooter) trimmedEnd.removeSuffix(INTERNAL_NOTIFICATION_FOOTER) else trimmedEnd).trim()
    if (body.isEmpty()) {
        val fallback = metadataText(metadata)
        return CompletionResult("note", "Note from Hermes", fallback.take(200_000), CompletionStatus.Done)
    }
    val title = metadataText(metadata).ifBlank { "Note from Hermes" }
    return noteFromBody(body, metadata) ?: CompletionResult("note", title.take(300), body.take(200_000), CompletionStatus.Done)
}

private fun noteFromBody(body: String, metadata: JSONObject?): CompletionResult? {
    if (mentionsCompletionProducer(metadata, "cron")) return scheduleNote(body, metadata) ?: cronCard(body, metadata)
    scheduleNote(body, metadata)?.let { return it }
    heartbeatNote(body)?.let { return it }
    watchNote(body)?.let { return it }
    processNote(body)?.let { result ->
        val hermesTitle = metadataText(metadata)
        return if (hermesTitle.isNotBlank()) result.copy(title = hermesTitle.take(300)) else result
    }
    if (delegationGroup.containsMatchIn(body) || delegationHeader.containsMatchIn(body) || mentionsCompletionProducer(metadata, "async_delegation")) {
        val title = metadataText(metadata).ifBlank { "Background jobs reported" }
        return CompletionResult("note", title.take(300), delegationReport(body).take(200_000), completionStatus(title))
    }
    foldedNote(body)?.let { return it }
    hookNote(body)?.let { return it }
    return null
}

private fun producerOfIdentity(identity: Any?): String? = when (identity) {
    is JSONArray -> identity.opt(0)?.let(::producerOfIdentity)
    is String -> runCatching { JSONArray(identity).opt(0) }.getOrNull()?.let(::producerOfIdentity) ?: identity
    else -> null
}

private fun mentionsCompletionProducer(metadata: JSONObject?, name: String): Boolean = when (val notes = metadata?.opt("completion_note")) {
    is JSONArray -> (0 until notes.length()).any { producerOfIdentity(notes.opt(it)) == name }
    null, JSONObject.NULL -> false
    else -> producerOfIdentity(notes) == name
}

private fun cronCard(body: String, metadata: JSONObject?): CompletionResult? {
    val first = body.lineSequence().firstOrNull().orEmpty().trim()
    if (first.isBlank()) return null
    val failure = scheduleFailure(body, metadataJobName(metadata))
    val jobId = metadataJobId(metadata).ifBlank { failure?.jobId.orEmpty() }
    return CompletionResult("cron", (failure?.name ?: first).take(300), body.take(200_000), scheduleStatus(metadata, failure), jobId, failure)
}

private fun scheduleNote(body: String, metadata: JSONObject?): CompletionResult? {
    if (body.startsWith(CRON_RESPONSE_PREFIX)) {
        val lines = body.lines()
        if (lines.size < 3) return null
        val name = lines[0].removePrefix(CRON_RESPONSE_PREFIX).trim()
        if (name.isBlank()) return null
        var at = 1
        var jobId = ""
        cronJobIdLine.matchEntire(lines[at].trimEnd('\r'))?.let {
            jobId = it.groupValues[1].trim().take(160)
            at++
        }
        if (at >= lines.size || lines[at].trimEnd('\r') != "-------------") return null
        at++
        if (at < lines.size && lines[at].isBlank()) at++
        var report = lines.drop(at).joinToString("\n").trim()
        val stop = report.lastIndexOf("\n\n")
        if (stop >= 0 && report.substring(stop + 2).startsWith(CRON_STOP_PREFIX)) report = report.substring(0, stop).trimEnd()
        val knownName = metadataJobName(metadata).ifBlank { name }
        val failure = scheduleFailure(report, knownName)
        val resolvedId = jobId.ifBlank { metadataJobId(metadata) }.ifBlank { failure?.jobId.orEmpty() }
        return CompletionResult("cron", (failure?.name ?: name).take(300), report.take(200_000), scheduleStatus(metadata, failure), resolvedId, failure)
    }
    val firstEnd = body.indexOf('\n')
    val first = (if (firstEnd >= 0) body.substring(0, firstEnd) else body).trimEnd('\r')
    val match = cronBotHeader.matchEntire(first) ?: return null
    val name = match.groupValues[1].trim()
    if (name.isBlank()) return null
    val report = if (firstEnd >= 0) body.substring(firstEnd + 1).trim() else ""
    val knownName = metadataJobName(metadata).ifBlank { name }
    val failure = scheduleFailure(report, knownName)
    val jobId = metadataJobId(metadata).ifBlank { failure?.jobId.orEmpty() }
    return CompletionResult("cron", (failure?.name ?: name).take(300), report.take(200_000), scheduleStatus(metadata, failure), jobId, failure)
}

private fun commandIn(text: String): String? {
    for (line in text.lineSequence()) if (line.startsWith("Command: ")) return line.removePrefix("Command: ").trim()
    return null
}

private fun commandAndReport(body: String, firstEnd: Int, marker: String): Pair<String, String>? {
    val at = body.indexOf(marker, firstEnd)
    if (at < 0) return null
    val command = commandIn(body.substring(firstEnd + 1, at)) ?: return null
    val tail = body.substring(at + marker.length)
    if (!tail.endsWith("]")) return null
    return command to tail.dropLast(1).trimEnd()
}

/** Only a bare file token with a letter and an extension: no path, and nothing invented from a shell word. */
private fun commandFile(command: String): String {
    for (raw in command.split(noteWhitespace).take(24)) {
        if (raw.isEmpty() || raw.startsWith("-") || '=' in raw || "://" in raw) continue
        val clean = raw.trim('"', '\'', '`', ',', ';', '(', ')')
        val name = clean.substringAfterLast('/').substringAfterLast('\\')
        if (!bareFileToken.matches(name) || !name.substringBeforeLast('.').any(Char::isLetter)) continue
        if (name.substringAfterLast('.').lowercase() !in scriptFileExtensions) continue
        return name
    }
    return ""
}

private fun heartbeatNote(body: String): CompletionResult? {
    if (!body.startsWith(HEARTBEAT_PREFIX) || !body.endsWith("]")) return null
    val firstEnd = body.indexOf('\n')
    if (firstEnd < 0) return null
    val first = body.substring(0, firstEnd).trimEnd('\r')
    if (" heartbeat #" !in first || " — still running after " !in first) return null
    val (command, report) = commandAndReport(body, firstEnd, "\nOutput since last heartbeat:\n") ?: return null
    return CompletionResult("note", "Background job still running", report.take(200_000), CompletionStatus.Done, commandFile(command))
}

private fun watchNote(body: String): CompletionResult? {
    if (!body.startsWith(BACKGROUND_PREFIX) || !body.endsWith("]")) return null
    val firstEnd = body.indexOf('\n')
    if (firstEnd < 0) return null
    val first = body.substring(0, firstEnd).trimEnd('\r')
    if (" matched watch pattern \"" !in first || !first.endsWith("\".")) return null
    val (command, report) = commandAndReport(body, firstEnd, "\nMatched output:\n") ?: return null
    return CompletionResult("note", "Background job matched a watch", report.take(200_000), CompletionStatus.Done, commandFile(command))
}

private fun processTitle(phrase: String, exit: String, command: String): String {
    val lower = phrase.trim().lowercase()
    val outcome = when {
        lower.startsWith("terminated by") -> "Terminated"
        lower.startsWith("marked lost") -> "Lost"
        lower.startsWith("completed normally") -> "Finished"
        else -> "Failed"
    }
    val code = exit.substringBefore(',').trim()
    val detail = if (outcome == "Finished" || outcome == "Failed") if (code.isBlank() || code == "0") "" else " (exit $code)" else ""
    val short = command.replace(noteWhitespace, " ").trim().let { if (it.length > 80) it.take(77) + "..." else it }
    return ("Background Process $outcome$detail" + if (short.isNotBlank()) ": $short" else "").take(300)
}

private fun processNote(body: String): CompletionResult? {
    if (!body.startsWith(BACKGROUND_PREFIX) || !body.endsWith("]")) return null
    val firstEnd = body.indexOf('\n')
    if (firstEnd < 0) return null
    val first = body.substring(0, firstEnd).trimEnd('\r')
    val match = processFirstLine.matchEntire(first) ?: return null
    val phrase = match.groupValues[1]
    val exit = match.groupValues[2]
    val (command, report) = commandAndReport(body, firstEnd, "\nOutput:\n") ?: return null
    val title = processTitle(phrase, exit, command)
    return CompletionResult("process", title, report.take(200_000), completionStatus(title))
}

private fun delegationReport(body: String): String {
    fun String.beforeDiagnostics() = delegationDiagnostic.find(this)?.let { substring(0, it.range.first) } ?: this
    fun String.withoutTruncation() = if (startsWith("[TRUNCATED — subagent hit its iteration cap;")) substringAfter('\n', "") else this
    val framed = delegationGroup.find(body)?.let { body.substring(it.range.last + 1) } ?: body
    return delegationBlock.splitToSequence(framed).mapNotNull { block ->
        val header = delegationHeader.find(block) ?: return@mapNotNull processNote(block)?.report ?: watchNote(block)?.report
        val payload = block.substring(header.range.last + 1)
        val resultMarker = delegationResult.find(payload)
        val tasks = if (header.groupValues[1] != "BATCH COMPLETE") emptyList() else {
            val starts = delegationTask.findAll(payload).toList()
            starts.mapIndexedNotNull { index, start ->
                val from = start.range.last + 1
                val until = starts.getOrNull(index + 1)?.range?.first ?: payload.length
                delegationTaskEnd.find(payload.substring(from, until))?.let { start.range.first..(from + it.range.last) }
            }
        }
        val preambleEnd = tasks.firstOrNull()?.first ?: resultMarker?.range?.first ?: payload.length
        val model = delegationModel.find(payload.take(preambleEnd))?.groupValues?.get(1)?.let { "The $it." }
        val report = when (header.groupValues[1]) {
            "TASK FAILED" -> payload.lineSequence().dropWhile { !it.startsWith("Status: ") }.drop(1).firstOrNull().orEmpty().let {
                if (it.startsWith("Error: ")) it.removePrefix("Error: ") else ""
            }
            "BATCH COMPLETE" -> if (tasks.isEmpty()) payload.substringAfter("\n--- ERROR ---", "").trimStart()
                .removePrefix("The batch did not complete successfully: ")
            else tasks.mapIndexedNotNull { index, task ->
                val result = payload.substring(task.last + 1, tasks.getOrNull(index + 1)?.first ?: payload.length)
                    .beforeDiagnostics().trim().withoutTruncation()
                val error = delegationError.matchEntire(result.substringBefore('\n').trimEnd('\r'))
                val text = if (error == null) result else listOf(error.groupValues[1], result.substringAfter('\n', "").trim())
                    .filter(String::isNotBlank).joinToString("\n")
                text.takeIf(String::isNotBlank)
            }.joinToString("\n\n")
            else -> resultMarker?.let { marker ->
                val result = payload.substring(marker.range.last + 1).withoutTruncation()
                val first = result.substringBefore('\n').trimEnd('\r')
                when {
                    first.startsWith("The subagent did not complete successfully (status=") -> {
                        val tail = result.substringAfter('\n', "")
                        val partialAt = delegationPartial.find(tail)?.range?.first ?: tail.length
                        listOf(tail.take(partialAt).beforeDiagnostics().trim(), tail.substring(partialAt).trim())
                            .filter(String::isNotBlank).joinToString("\n\n")
                    }
                    first.startsWith("The subagent was interrupted before completing") -> result.removePrefix("The subagent was interrupted before completing").removePrefix(": ").removePrefix(".").trim()
                    else -> result
                }
            }.orEmpty()
        }
        listOfNotNull(model, report.trim().takeIf(String::isNotBlank)).joinToString("\n\n").takeIf(String::isNotBlank)
    }.joinToString("\n\n").ifBlank { "No result saved." }
}

private fun foldedNote(body: String): CompletionResult? {
    val firstEnd = body.indexOf('\n')
    val first = (if (firstEnd >= 0) body.substring(0, firstEnd) else body).trimEnd('\r')
    if (firstEnd < 0) return null
    val rest = body.substring(firstEnd + 1).trim()
    if (rest.isEmpty()) return null
    if (coalescedHeaderLine.matches(first)) {
        val results = rest
            .removePrefix("Treat these results as one completion batch and send at most one consolidated user-facing response.").trim()
            .removeSuffix("If a result does not change the current conclusion, absorb it silently.]").trim()
            .replace(coalescedOmission, "$1")
        return results.takeIf(String::isNotBlank)?.let {
            CompletionResult("note", "Background jobs reported", it.take(200_000), CompletionStatus.Done)
        }
    }
    if (!foldHeaderLine.matches(first)) return null
    val blocks = foldedBlockBreak.split(rest).mapNotNull { block ->
        var text = block.trim()
        if (text.startsWith("[IMPORTANT: ")) text = text.removePrefix("[IMPORTANT: ")
        if (text.endsWith("]")) text = text.dropLast(1).trimEnd()
        text.trim().takeIf(String::isNotBlank)
    }
    val report = if (blocks.isEmpty()) rest else blocks.joinToString("\n\n")
    return CompletionResult("note", "Background jobs reported", report.take(200_000), CompletionStatus.Done)
}

private fun hookNote(body: String): CompletionResult? {
    if (!body.startsWith(HOOK_WAKE_PREFIX)) return null
    val firstEnd = body.indexOf('\n')
    if (firstEnd < 0) return null
    val first = body.substring(0, firstEnd).trimEnd('\r')
    if (!first.endsWith("]")) return null
    val closing = hookWakeEnd.find(body) ?: return null
    if (closing.range.first <= firstEnd) return null
    return CompletionResult("note", "Shell hook ran", body.substring(firstEnd + 1, closing.range.first).trim().take(200_000), CompletionStatus.Done)
}

/** A scheduled post's job: only the post's own Hermes job id; a missing id or a job that is gone has no footer. */
internal fun scheduledJobForCompletion(completion: CompletionResult, jobs: List<JSONObject>): JSONObject? {
    if (completion.kind != "cron" || completion.jobId.isBlank()) return null
    return jobs.firstOrNull { it.string("id") == completion.jobId }
}

/** A failure card may open its schedule even when it is older than the job's newest post; a successful old post still gets no footer. */
internal fun scheduledJobForFailure(completion: CompletionResult?, jobs: List<JSONObject>): JSONObject? {
    return completion?.takeIf { it.kind == "cron" && it.failure != null }?.let { scheduledJobForCompletion(it, jobs) }
}

internal enum class ScheduledFooterState { None, Paused, Running, Active }
internal fun scheduledFooterState(job: JSONObject): ScheduledFooterState = when {
    scheduleEnded(job) || job.string("state") == "error" -> ScheduledFooterState.None
    !schedulePaused(job) -> ScheduledFooterState.Active
    scheduleState(job) == "Running" -> ScheduledFooterState.Running
    else -> ScheduledFooterState.Paused
}

/** The one scheduled post per matched job that may show its footer: the newest in transcript order; an ended job has none. */
internal fun newestScheduledPostJobs(messages: List<Message>, jobs: List<JSONObject>): Map<String, JSONObject> {
    val live = jobs.filter { scheduledFooterState(it) != ScheduledFooterState.None }
    if (live.isEmpty()) return emptyMap()
    val matched = LinkedHashMap<String, JSONObject>()
    for (message in messages) {
        val completion = message.completion ?: continue
        scheduledJobForCompletion(completion, live)?.let { matched[message.id] = it }
    }
    val newest = LinkedHashMap<String, String>()
    for ((messageId, job) in matched) {
        newest[job.string("id").ifBlank { job.string("name") }] = messageId
    }
    return newest.values.associateWith { matched.getValue(it) }
}

/** How long another profile's scheduled-post answer serves History's thread rows before it is read again. */
internal const val THREAD_SCHEDULES_TTL = 120_000L
internal fun threadSchedulesFresh(saved: JSONObject?, now: Long): Boolean {
    if (saved == null || saved.has("_error")) return false
    val at = saved.optLong("_cached_at")
    return at > 0L && now >= at && now - at < THREAD_SCHEDULES_TTL
}

/** One line under a reply: what its tools did, in the words the chat uses. */
internal sealed interface ReplyOutcome {
    data class Schedule(val time: String, val jobId: String = "") : ReplyOutcome
    data class Sent(val target: String) : ReplyOutcome
    data class Files(val count: Int, val paths: List<String> = emptyList()) : ReplyOutcome
    data class Learned(val count: Int) : ReplyOutcome
}

/** The schedule as the owner reads a time, when Hermes gave one; otherwise its own expression. */
internal fun scheduleOutcomeTime(value: String): String {
    val clean = value.trim()
    val clock = Regex("^\\s*(\\d{1,2}):(\\d{2})\\s*$").find(clean)
    if (clock != null) return clock.groupValues[1].padStart(2, '0') + ":" + clock.groupValues[2]
    return clean.take(40)
}

private val movedFile = Regex("^# Moved: (.+?) -> .+$", RegexOption.MULTILINE)

/** [answers] is what Hermes answered each step, in order: a new schedule's id and the files really written are named only there. */
internal fun replyOutcomes(tools: List<JSONObject>, answers: List<String> = emptyList()): List<ReplyOutcome> {
    val out = mutableListOf<ReplyOutcome>()
    val files = LinkedHashSet<String>()
    var unnamedFiles = 0
    for ((index, tool) in tools.withIndex()) {
        val name = tool.rawToolName()
        val args = jsonObjectOf(tool.argumentsValue())
        fun answer() = answers.getOrNull(index)?.let { runCatching { JSONObject(it) }.getOrNull() }
        when (name) {
            "cronjob", "cronjob_manage", "cron", "schedule" -> if (args?.string("action") in setOf("", "create", "add", "update")) {
                val time = scheduleOutcomeTime(listOf("schedule", "cron", "when", "time").firstNotNullOfOrNull { key -> args?.optString(key)?.takeIf(String::isNotBlank) }.orEmpty())
                if (out.none { it is ReplyOutcome.Schedule }) {
                    val said = answer()
                    val id = said?.string("job_id").orEmpty().ifBlank { said?.optJSONObject("job")?.string("job_id").orEmpty() }.ifBlank { args?.string("job_id").orEmpty() }
                    out += ReplyOutcome.Schedule(time, id)
                }
            }
            "send_message" -> if (args != null) {
                // A target reads "telegram" or "telegram:<chat>": the messenger is what comes first.
                val target = listOf("platform", "target", "channel", "destination").firstNotNullOfOrNull { key -> args.optString(key).takeIf(String::isNotBlank) }
                    ?.substringBefore(':')?.substringBefore('/')?.trim()?.replaceFirstChar { it.uppercase() }.orEmpty()
                if (target.isNotBlank() && out.none { it is ReplyOutcome.Sent }) out += ReplyOutcome.Sent(target)
            }
            "write_file", "patch" -> {
                val said = answer()
                val written = said?.optJSONArray("files_modified")?.strings().orEmpty().ifEmpty { listOfNotNull(args?.string("path")?.takeIf(String::isNotBlank)) }
                // Hermes lists a deleted file, and the old name of a moved one, as modified too: neither is there to open.
                val gone = said?.optJSONArray("files_deleted")?.strings().orEmpty() - said?.optJSONArray("files_created")?.strings().orEmpty().toSet() +
                    movedFile.findAll(said?.string("diff").orEmpty()).map { it.groupValues[1] }
                files -= gone.toSet()
                if (written.isEmpty()) unnamedFiles++ else files += written - gone.toSet()
            }
        }
    }
    if (files.size + unnamedFiles > 0) out += ReplyOutcome.Files(files.size + unnamedFiles, files.toList())
    return out
}

/** What each reply taught Hermes, by the id of its turn's last message with steps: the one that carries the outcome chips. */
internal fun learnedByOutcomeMessage(messages: List<Message>): Map<String, List<LearningNote>> {
    val found = LinkedHashMap<String, List<LearningNote>>()
    var host = ""
    for (message in messages) when {
        message.displayKind == "learning" -> message.learning.filter(::isLearnedCardNote).takeIf { host.isNotBlank() && it.isNotEmpty() }
            ?.let { found[host] = found[host].orEmpty() + it }
        message.role == "user" || message.isNoteCompletion -> host = ""
        message.role == "assistant" && message.tools.isNotEmpty() -> host = message.id
    }
    return found
}

internal data class PluginCardInfo(
    val pluginId: String,
    val cardId: String,
    val directive: String,
    val attrs: JSONObject,
    val text: String,
)

internal fun pluginCardInfo(note: LearningNote): PluginCardInfo? {
    if (note.kind != "plugin") return null
    return PluginCardInfo(
        pluginId = note.detail.string("plugin_id").take(128).ifBlank { "plugin" },
        cardId = note.detail.string("card_id").take(64),
        directive = note.detail.string("directive").take(64),
        attrs = note.detail.optJSONObject("attrs") ?: JSONObject(),
        text = note.text,
    )
}

/** Seconds of reasoning to the words the header shows; no timing in history reads plainly "Thought". */
internal fun reasoningWords(seconds: Int?, translate: (String) -> String): String = when {
    seconds == null -> translate("Thought")
    seconds < 1 -> translate("Thought briefly")
    else -> translate("Thought for {0} s").replace("{0}", "$seconds")
}

/** History's own live mark: the inventory wins when Hermes answered, and active_stream_id covers an older Hermes or the first second. */
internal fun historyChatPresence(inventory: Map<String, String>?, id: String, activeStreamId: String): BeaconPresence = when {
    inventory == null -> if (activeStreamId.isNotBlank()) BeaconPresence.Thinking else BeaconPresence.Idle
    inventory[id] == "waiting" -> BeaconPresence.NeedsYou
    inventory[id] != null -> BeaconPresence.Thinking
    else -> BeaconPresence.Idle
}

/** The one-line thing an approval receipt names: its command, folder or site. Made plain before the cut, so a long name is cut as the words a person reads. */
internal fun approvalReceiptTarget(prompt: JSONObject): String {
    val command = prompt.string("command")
    val description = prompt.string("description").lineSequence().first().trim()
    // A plugin's own rule is asked as "<tool> (plugin approval rule)" (approval/gate.py:1787): no words a person reads, so the description says what it
    // is when it reads as a sentence, and nothing here does otherwise - a folder or a site beside it is the command's own.
    val fields = if (pluginRuleCommand.matches(command)) listOf(description.takeIf(::readsAsSentence).orEmpty(), prompt.string("path"), prompt.string("host"))
        else listOf(command, prompt.string("path"), prompt.string("host"), description)
    return plainApprovalTarget(fields.firstOrNull { it.isNotBlank() }.orEmpty().lineSequence().first().trim()).take(120)
}

/** A line of Hermes' own words for a person: more than one word, opening with a letter. A bare key, a blob or a command is no sentence, nor is what Hermes says for a rule without a reason. */
private fun readsAsSentence(line: String): Boolean = line.count { it == ' ' } >= 1 && line.first().isLetter() && !line.startsWith("Plugin requires approval for ")

/** The one line an approval receipt shows: its choice in the owner's words and the target Hermes saved. */
internal fun approvalReceiptText(note: LearningNote, translate: (String) -> String): String {
    val choice = note.detail.string("choice")
    val denied = choice == "deny" || choice == "denied"
    // PLUGIN-S3: on a new-job card "always" granted new jobs that only message the person, so the settled line says that, not "Always allowed".
    val schedule = note.detail.string("kind") == "schedule"
    // ROW 523: what became of the card the answer let through, once Hermes said it: the line keeps our short words where they can be true.
    val outcome = note.detail.string("outcome")
    val kind = note.outcomeKind
    // An always-allow receipt keeps its permission line when the job was saved.
    if (outcome.isNotBlank() && !denied && (choice != "always" || kind != "saved")) {
        val spoken = when (kind) {
            "saved" -> translate("Saved")
            "unregistered" -> translate("Saved, not started yet")
            "not_saved" -> translate("Not saved")
            "left_out" -> translate("Left out")
            else -> ""
        }
        if (spoken.isBlank()) return outcome
        val names = outcome.trim().substringAfter(": ").takeIf { it.startsWith("\"") }
            ?: plainApprovalTarget(note.detail.string("target"))
        return if (names.isBlank()) spoken else joinDots(spoken, names)
    }
    val label = when {
        denied -> translate("Denied")
        choice == "once" -> translate("Allowed once")
        choice == "always" -> translate(if (schedule) "New jobs allowed" else "Always allowed")
        else -> translate("Allowed for this chat")
    }
    // Lines saved by an earlier version hold the raw command too, so the words are made plain here, at the drawing.
    val target = plainApprovalTarget(note.detail.string("target"))
    return if (target.isNotBlank() && !denied) joinDots(label, target) else label
}

/** ROW 523: Hermes' short reason under a card it did not save, in the owner's language; nothing under a card that needs none. */
internal fun approvalReceiptDetail(note: LearningNote, translate: (String) -> String): String = when {
    note.detail.string("choice") in setOf("deny", "denied") -> ""
    note.detail.string("choice") == "always" && note.detail.string("kind") == "schedule" &&
        note.detail.string("outcome").isNotBlank() && (note.outcomeKind == "mixed" || note.outcomeKind.isEmpty()) -> translate("New jobs allowed")
    else -> when (note.outcomeKind) {
        "not_saved" -> translate("Its time had passed, or Hermes refused it.")
        "unregistered" -> translate("Pause and resume it to try again.")
        else -> ""
    }
}

/** Whether the card's answer is still what stands: yes with no outcome yet or with every job saved, no when Hermes could not. Null: a job they left out themselves, or words this app cannot read. */
internal fun approvalReceiptSaved(note: LearningNote): Boolean? = if (note.detail.string("outcome").isBlank()) true else when (note.outcomeKind) {
    "saved" -> true
    "not_saved", "unregistered" -> false
    else -> null
}

/** A tool's own name in brackets around a command ("<cronjob_manage> (schedule \"…\")", approval/gate.py:1787, tools/cronjob_consent.py:555) is not words a
 *  person reads: a schedule keeps its job's own name quoted, any other command the words in its brackets, and a bare "<tool>" nothing, so the receipt falls to its next field. */
internal fun plainApprovalTarget(command: String): String {
    if (command == PLUGIN_RULE_WORDS) return ""
    val inner = toolCommand.find(command)?.groupValues?.get(1)?.trim() ?: return command
    return if (inner == PLUGIN_RULE_WORDS) "" else scheduleCommand.find(inner)?.groupValues?.get(1)?.trim() ?: inner
}
// The brackets may be cut away: a line saved before the cut was made plain holds the raw command, cut at 120 characters.
private val toolCommand = Regex("^<[^<>\\s]{1,60}>(?:\\s*\\((.*?)\\)?)?$")
private val scheduleCommand = Regex("^(?:new\\s+)?schedule\\s+(\".*?\"?)$")
private val pluginRuleCommand = Regex("^<[^<>\\s]{1,60}>\\s*\\(plugin approval rule\\)$")
private const val PLUGIN_RULE_WORDS = "plugin approval rule"

internal fun waitingChange(note: LearningNote): WaitingChange? {
    val id = note.detail.string("pending_id")
    if (id.isBlank() || !id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) return null
    val subsystem = when (note.kind) {
        "memory", "user", "profile" -> "memory"
        "skill" -> "skills"
        else -> return null
    }
    return WaitingChange(
        id = id,
        subsystem = subsystem,
        action = note.detail.string("action"),
        summary = note.text.take(300),
        name = note.detail.string("name").take(120),
        gist = note.detail.string("description").take(300),
        createdAt = note.at / 1000L,
    )
}

internal fun skillBefore(note: LearningNote): String = note.detail.string("old").take(4_000)
internal fun skillAfter(note: LearningNote): String = note.detail.string("new").take(4_000)
internal fun noteDecision(note: LearningNote): String = note.detail.string("decision")

internal fun decidedLearningNote(note: LearningNote, response: JSONObject, approve: Boolean): LearningNote {
    val detail = JSONObject(note.detail.toString()).put("decision_pending", false)
    val ok = response.optBoolean("ok")
    if (ok) detail.put("decision", if (approve) "applied" else "discarded")
    response.optString("message").takeIf { it.isNotBlank() }?.let { detail.put("answer", it) }
    pendingAnswerText(response).takeIf { it.isNotBlank() }?.let { detail.put("answer", it) }
    // The decision and receipt live in detail; Hermes' own sentence stays in text for the card.
    return note.copy(detail = detail)
}

/** A20: one vibe reaction at most once a minute, and never while a call runs. */
internal fun vibeReactionAllowed(kind: String, at: Long, lastAt: Long, inCall: Boolean): Boolean =
    kind == "vibe" && !inCall && at - lastAt >= 60_000L
