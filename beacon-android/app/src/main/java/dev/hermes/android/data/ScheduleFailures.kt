package dev.hermes.android.data

import java.util.Locale

internal const val COULDNT_FINISH_LINE = "Couldn't finish."
internal const val SCHEDULE_TOO_LONG_LINE = "The schedule's prompt is too long for the model."
internal const val SCHEDULE_PROVIDER_BLOCKED_LINE = "The model's provider blocked the request."
internal const val CHAT_GONE_LINE = "Its chat is gone."
internal const val NOT_DELIVERED_LINE = "The result couldn't be delivered."
internal const val MAYBE_DELIVERED_LINE = "It may not have been delivered."

enum class ScheduleFailureKind(val line: String) {
    Finish(COULDNT_FINISH_LINE),
    NotStart("Didn't run."),
    ChatGone(CHAT_GONE_LINE),
    DeliveryFailed(NOT_DELIVERED_LINE),
    MaybeDelivered(MAYBE_DELIVERED_LINE),
}

/** A runner or provider cause Hermes names. */
enum class ScheduleFailureCause(val line: String) {
    SignIn(MODEL_SIGN_IN_ERROR),
    Credits(OUT_OF_CREDITS_ERROR),
    Busy(MODEL_BUSY_ERROR),
    Timeout(MODEL_TIMED_OUT_ERROR),
    NoAnswer(MODEL_NO_ANSWER_ERROR),
    TooLong(SCHEDULE_TOO_LONG_LINE),
    Rejected(MODEL_REJECTED_ERROR),
    Blocked(SCHEDULE_PROVIDER_BLOCKED_LINE),
    ReasoningLevel("The model doesn't allow this reasoning level."),
    ScriptTimeout("The script timed out."),
    ScriptFailed("Its script failed."),
    Stalled("It stopped responding."),
}

data class ScheduleFailure(
    val kind: ScheduleFailureKind,
    val name: String,
    val cause: ScheduleFailureCause? = null,
    val jobId: String = "",
)

private const val FAILED_HEADER = "failed:"
private const val DID_NOT_RUN_HEADER = "did not run:"
private const val DELIVERY_FAILED_HEADER = "ran, but delivering its result failed:"
private const val MAYBE_DELIVERED_HEADER = "ran, but its result may not have been delivered:"
private val failureHeaders = listOf(
    ScheduleFailureKind.Finish to FAILED_HEADER,
    ScheduleFailureKind.NotStart to DID_NOT_RUN_HEADER,
    ScheduleFailureKind.DeliveryFailed to DELIVERY_FAILED_HEADER,
    ScheduleFailureKind.MaybeDelivered to MAYBE_DELIVERED_HEADER,
)
// phone_delivery.py and mobile.py store names as name[:120], while Hermes' notice keeps the full name.
private const val STORED_NAME_CHARS = 120

private val noticeStarts = listOf("\u26A0\uFE0F Cron '", "\u26A0 Cron '", "\u26D4 Cron '")
private val scheduleRunId = Regex("hermes cron runs ([A-Za-z0-9_-]{1,160})")
private val goneThread = Regex("""^(?:(?:live adapter send failed|(?:live adapter )?delivery to [^\r\n]+? failed|delivery error):\s*)?That thread is no longer available(?=[.;]| \(target |$)""", RegexOption.IGNORE_CASE)
private val unknownDelivery = listOf(
    ": delivery not confirmed:",
    "outcome is unknown", "could not persist its outcome", "may not have been delivered",
    "the send may still be in flight", "completion unverified; do not resend", "returned unconfirmed result (",
)
private val unverifiedBotDelivery = Regex(
    """bot-chat:(?:[^;]+?) ambiguous \(receipt |bot-chat delivery to profile '[^']+' unverified: (?!no canonical Bot Chat)""",
    RegexOption.IGNORE_CASE,
)
private val causeLines = listOf(
    "its script timed out" to ScheduleFailureCause.ScriptTimeout,
    "its script or monitor source did not finish successfully" to ScheduleFailureCause.ScriptFailed,
    "the job stalled" to ScheduleFailureCause.Stalled,
    "the AI model service did not respond in time" to ScheduleFailureCause.Timeout,
    "the AI model service was rate-limited (too many requests)" to ScheduleFailureCause.Busy,
    "the AI model service is overloaded right now" to ScheduleFailureCause.Busy,
    "the AI model service returned an internal error" to ScheduleFailureCause.NoAnswer,
    "the AI model service says the account's usage or credit limit is reached" to ScheduleFailureCause.Credits,
    "the AI model service rejected the sign-in" to ScheduleFailureCause.SignIn,
    "a firewall/CDN in front of the AI model service blocked the request" to ScheduleFailureCause.Blocked,
    "the AI model service does not serve requests from this region" to ScheduleFailureCause.Rejected,
    "the AI model service does not allow the configured reasoning level for this model" to ScheduleFailureCause.ReasoningLevel,
    "the AI model service's prompt-injection guardrail rejected the request" to ScheduleFailureCause.Blocked,
    "the model this job uses was not found at the AI model service" to ScheduleFailureCause.Rejected,
    "the AI model service's safety filter rejected the request" to ScheduleFailureCause.Rejected,
    "the AI model service refused the request because of a policy on the account" to ScheduleFailureCause.Blocked,
    "the job's context holds a connected-app result that needs a model that does not train on data" to ScheduleFailureCause.Rejected,
    "the job's request grew too large for the model" to ScheduleFailureCause.TooLong,
)

private fun leadingNoticeText(text: String): String = text.trimStart { it.isWhitespace() || it == '\uFEFF' }

private fun noticeStart(text: String): Int = noticeStarts.firstOrNull(text::startsWith)?.length ?: 0

internal fun looksLikeScheduleNotice(text: String): Boolean = noticeStart(leadingNoticeText(text)) > 0

private fun scheduleNameMatches(noticeName: String, knownName: String): Boolean {
    val notice = noticeName.trim()
    val known = knownName.trim()
    if (known.isEmpty() || notice == known) return true
    val noticeCut = notice.removeSuffix("...").removeSuffix("\u2026").trimEnd()
    val knownCut = known.removeSuffix("...").removeSuffix("\u2026").trimEnd()
    return noticeCut.length < notice.length && noticeCut.isNotEmpty() && known.startsWith(noticeCut) ||
        knownCut.length < known.length && knownCut.isNotEmpty() && notice.startsWith(knownCut) ||
        known.length >= STORED_NAME_CHARS && notice.startsWith(known)
}

/** Keep the complete name when either side is a cut of the other. */
private fun scheduleName(noticeName: String, knownName: String): String {
    val notice = noticeName.trim()
    val known = knownName.trim()
    val noticeCut = notice.removeSuffix("...").removeSuffix("\u2026").trimEnd()
    return if (noticeCut.length < notice.length && noticeCut.isNotEmpty() && known.startsWith(noticeCut)) known else notice
}

private fun failureCause(body: String): ScheduleFailureCause? =
    causeLines.firstOrNull { body.startsWith(it.first, ignoreCase = true) }?.second
        ?: ScheduleFailureCause.ScriptFailed.takeIf { body.contains(" No model was invoked. The captured output is in ") }

private fun extractedJobId(text: String): String = scheduleRunId.findAll(text).lastOrNull()?.groupValues?.get(1).orEmpty()

/**
 * Hermes names the schedule before the report. A supplied name can itself contain a header.
 */
internal fun scheduleFailure(text: String, knownName: String = ""): ScheduleFailure? {
    val leading = leadingNoticeText(text)
    val start = noticeStart(leading).takeIf { it > 0 } ?: return null
    val trimmed = leading.trimEnd()
    val known = knownName.trim()
    if (known.isNotEmpty() && trimmed.startsWith(known, start)) {
        val quote = start + known.length
        if (trimmed.getOrNull(quote) == '\'') {
            failureHeaderAt(trimmed, quote)?.let { return failureAt(trimmed, start, quote, known, it) }
        }
    }
    if (known.length > STORED_NAME_CHARS) {
        val cut = known.offsetByCodePoints(0, minOf(known.codePointCount(0, known.length), STORED_NAME_CHARS))
        val quote = start + cut
        if (trimmed.getOrNull(quote) == '\'' && trimmed.regionMatches(start, known, 0, cut)) {
            failureHeaderAt(trimmed, quote)?.let { return failureAt(trimmed, start, quote, known, it, known) }
        }
    }
    var quote = trimmed.indexOf('\'', start)
    while (quote >= 0) {
        val header = failureHeaderAt(trimmed, quote)
        if (header != null && quote > start) return failureAt(trimmed, start, quote, known, header)
        quote = trimmed.indexOf('\'', quote + 1)
    }
    return null
}

private fun failureHeaderAt(text: String, quote: Int): Pair<ScheduleFailureKind, Int>? {
    var after = quote + 1
    if (after >= text.length || !text[after].isWhitespace()) return null
    while (after < text.length && text[after].isWhitespace()) after++
    val header = failureHeaders.firstOrNull { (_, head) -> text.startsWith(head, after, ignoreCase = true) }
    if (header != null) return header.first to (after + header.second.length)
    val left = when {
        text.endsWith("...") -> text.length - 3
        text.endsWith("\u2026") -> text.length - 1
        else -> text.length
    } - after
    return failureHeaders.firstOrNull { (_, head) ->
        left in 1 until head.length && text.regionMatches(after, head, 0, left, ignoreCase = true)
    }?.let { it.first to text.length }
}

private fun failureAt(
    text: String, start: Int, quote: Int, known: String,
    header: Pair<ScheduleFailureKind, Int>, exactName: String? = null,
): ScheduleFailure? {
    val (parsedKind, bodyStart) = header
    val quotedName = exactName ?: text.substring(start, quote).trim()
    if (quotedName.isEmpty() || !scheduleNameMatches(quotedName, known)) return null
    val body = text.substring(bodyStart).trimStart()
    val kind = if (parsedKind == ScheduleFailureKind.DeliveryFailed) scheduleDeliveryFailure(body) ?: parsedKind else parsedKind
    return ScheduleFailure(
        kind = kind,
        name = scheduleName(quotedName, known),
        cause = if (kind == ScheduleFailureKind.Finish) failureCause(body) else null,
        jobId = extractedJobId(text),
    )
}

/** A delivery error in the adapter's own words. */
internal fun scheduleDeliveryFailure(error: String): ScheduleFailureKind? = when {
    error.isBlank() -> null
    unknownDelivery.any { error.contains(it, ignoreCase = true) } || unverifiedBotDelivery.containsMatchIn(error) -> ScheduleFailureKind.MaybeDelivered
    goneThread.containsMatchIn(error.trimStart()) -> ScheduleFailureKind.ChatGone
    else -> ScheduleFailureKind.DeliveryFailed
}

private val deliveryForms = mapOf(
    "live adapter delivery to " to listOf(" failed:"),
    "live adapter send to " to listOf(" timed out ", " delivered ", " returned unconfirmed result "),
    "relay delivery to " to listOf(" failed"),
    "standalone send to " to listOf(" timed out "),
    "delivery to " to listOf(" failed:", " skipped "),
    "live adapter send skipped (empty text and no media) for " to listOf(""),
    "standalone send skipped (empty text and no media) for " to listOf(""),
    "delivery target '" to listOf("' skipped:"),
    "bot-chat delivery to profile '" to listOf("' unverified:"),
)
private val deliverySeparator = Regex("; (?!send outcome is unknown|outcome is unknown|send was not retried|do not resend)")

// A topic can itself contain "; " or ")". Match the longest configured name before splitting the report.
internal fun scheduleDeliveryTargets(error: String, targets: List<String>): Map<String, String> = buildMap {
    var start = 0
    while (start < error.length) {
        var end = deliverySeparator.find(error, start)?.range?.first ?: error.length
        val first = error.substring(start, end)
        val form = deliveryForms.entries.firstOrNull { first.startsWith(it.key) }
        val (prefix, ends) = when {
            form != null -> form.key to form.value
            first.startsWith("room:") -> "" to listOf(": ", " delivery failed:")
            first.startsWith("bot-chat:") -> "" to listOf(" ambiguous (receipt ", " claimed (receipt ", " queued (receipt ", " failed (receipt ")
            " media attachment(s) not delivered to " in first -> first.substringBefore("not delivered to ") + "not delivered to " to listOf(": ", " (live adapter")
            " (target " in first -> first.substringBefore(" (target ") + " (target " to listOf(")")
            else -> { start = end + 2; continue }
        }
        val at = start + prefix.length
        var winner: String? = null
        var longest = 0
        for (id in targets) {
            val name = when {
                prefix == "bot-chat delivery to profile '" -> when {
                    id == "bot-chat" -> "(own)"
                    id.startsWith("bot-chat:") -> id.substringAfter(':')
                    else -> continue
                }
                id == "bot-chat" && prefix.isEmpty() -> "bot-chat:(own)"
                id == "phone" && error.startsWith("phone:phone", at) -> "phone:phone"
                else -> id
            }
            if (name.length < longest || !error.startsWith(name, at)) continue
            val after = at + name.length
            if (ends.none { tail -> error.startsWith(tail, after) &&
                    (tail != "" && tail != ")" && tail != " failed" || after + tail.length == error.length || error.startsWith("; ", after + tail.length)) }) continue
            winner = id.takeIf { name.length > longest }
            longest = name.length
        }
        if (longest == 0 && prefix != "bot-chat delivery to profile '") {
            val resolved = first.drop(prefix.length)
            val platform = resolved.substringBefore(':', "")
            if (platform.isNotEmpty() && platform != "local" && platform != "phone" && platform != "bot-chat" && resolved.length > platform.length + 1 &&
                targets.singleOrNull { it.substringBefore(':') == platform } == platform) winner = platform
        }
        if (at + longest > end) end = deliverySeparator.find(error, at + longest)?.range?.first ?: error.length
        val part = error.substring(start, end)
        start = end + 2
        val id = winner ?: continue
        val line = scheduleDeliveryFailure(part)?.line ?: continue
        if (this[id] == MAYBE_DELIVERED_LINE || this[id] == CHAT_GONE_LINE && line == NOT_DELIVERED_LINE) continue
        put(id, line)
    }
}

internal fun failureWords(failure: ScheduleFailure, translate: (String) -> String = { it }): String =
    translate(failure.cause?.line ?: failure.kind.line)

internal fun searchableFailureText(failure: ScheduleFailure, translate: (String) -> String = { it }): String =
    failure.name + "\n" + failureWords(failure, translate)

private val rawErrorType = Regex("""^(?:[\w.]+\.)?[A-Z]\w*(?:Error|Timeout|Exception)\s*:\s*""")
private val rawHttpStatus = Regex("""(?i)(?:\bHTTP\b|\bError code\b|\bstatus(?: code)?\b)\W{0,3}([45]\d\d)\b""")
private val schedulerInactivity = Regex("""idle for \d+s\s*\(limit \d+s\)""")
private val scriptFailures = listOf(
    "script exited with code", "script execution failed", "script not found", "script path is not a file",
    "script cancelled", "blocked: script path", "interpreter must be ", "interpreter not found:",
    "interpreter path is not a file:", "interpreter is not executable:", "unable to resolve interpreter path",
    "cannot run .sh/.bash script", "monitor_url fetch failed", "monitor_url must be http(s):",
    "monitor_url blocked:", "monitor_url redirect without a location header", "monitor_url exceeded ",
    "monitor job has neither",
)

/** Hermes's runner shapes win over status codes in captured script output. */
internal fun rawScheduleFailureCause(raw: String, noAgent: Boolean = false): ScheduleFailureCause? {
    val line = raw.trimStart()
    val lower = line.lowercase(Locale.ROOT)
    val detail = lower.substring(rawErrorType.find(line)?.range?.last?.plus(1) ?: 0)
    return when {
        detail.startsWith("script timed out") -> ScheduleFailureCause.ScriptTimeout
        scriptFailures.any(detail::startsWith) -> ScheduleFailureCause.ScriptFailed
        schedulerInactivity.containsMatchIn(detail) -> ScheduleFailureCause.Stalled
        noAgent -> if (line.isBlank()) null else ScheduleFailureCause.ScriptFailed
        else -> {
            val status = rawHttpStatus.find(line)?.groupValues?.get(1)?.toIntOrNull()
                ?: line.toIntOrNull()?.takeIf { it in 400..599 }
            when {
                (status == null || status == 400 || status == 403) &&
                    ("reasoning_effort_not_allowed" in detail ||
                        "reasoning level isn't available for the selected model in your workspace" in detail) -> ScheduleFailureCause.ReasoningLevel
                status != null -> when (status) {
                    401 -> ScheduleFailureCause.SignIn
                    402 -> ScheduleFailureCause.Credits
                    403 -> ScheduleFailureCause.Blocked
                    429 -> ScheduleFailureCause.Busy
                    408, 504 -> ScheduleFailureCause.Timeout
                    in 500..599 -> ScheduleFailureCause.NoAnswer
                    else -> null
                }
                else -> when (detail) {
                    "reasoning_configuration" -> ScheduleFailureCause.ReasoningLevel
                    "timeout" -> ScheduleFailureCause.Timeout
                    "auth", "auth_permanent", "provider_reauth_required" -> ScheduleFailureCause.SignIn
                    "billing", "billing_unverified" -> ScheduleFailureCause.Credits
                    "rate_limit", "upstream_rate_limit", "overloaded", "free_tier_rate_limited", "free_tier_at_capacity" -> ScheduleFailureCause.Busy
                    "server_error", "free_tier_outage", "invalid_response", "empty_response" -> ScheduleFailureCause.NoAnswer
                    "context_overflow", "payload_too_large" -> ScheduleFailureCause.TooLong
                    "provider_policy_blocked", "guardrail_blocked", "upstream_blocked" -> ScheduleFailureCause.Blocked
                    "model_not_found", "model_entitlement", "format_error" -> ScheduleFailureCause.Rejected
                    else -> null
                }
            }
        }
    }
}
