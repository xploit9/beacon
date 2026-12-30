package dev.hermes.android

import java.util.Locale

internal const val WAITING_FOR_MODEL = "Waiting for the model"
private const val WAITING_SINCE = "Waiting for the model · {0}"
private const val LOADING_MODEL = "Loading the model · {0}%"
private const val READING_CHAT = "Reading the chat"
private const val READING_CHAT_SHARE = "Reading the chat · {0}%"
private const val TRY_AGAIN_IN = "Trying again in {0}"
private const val BUSY_AGAIN_IN = "Model busy · trying again in {0}"
private const val LIMIT_AGAIN_IN = "Limit reached · trying again in {0}"
private const val LIMIT_RESETS_AGAIN_IN = "Limit resets in {1} · trying again in {0}"
private const val RECONNECTING_TO_MODEL = "No answer from the model. Reconnecting…"
private const val SWITCHING_TO_BACKUP = "Switching to the backup model…"
private const val ASKING_TO_FINISH = "Asking the model to finish its answer…"
private const val MODEL_STILL_UNAVAILABLE = "The model is still unavailable."
private const val MODEL_BUSY = "Model busy"
private const val LIMIT_REACHED = "Limit reached"
private const val WAITING_FOR_NETWORK = "Hermes is waiting for the network"
private const val NETWORK_STILL_UNAVAILABLE = "Hermes gave up waiting for the network."

/** Every sentence a wait becomes, for the translation list. */
internal val WaitStrings = listOf(WAITING_FOR_MODEL, WAITING_SINCE, LOADING_MODEL, READING_CHAT, READING_CHAT_SHARE, TRY_AGAIN_IN, BUSY_AGAIN_IN,
    LIMIT_AGAIN_IN, LIMIT_RESETS_AGAIN_IN, RECONNECTING_TO_MODEL, SWITCHING_TO_BACKUP, ASKING_TO_FINISH, MODEL_STILL_UNAVAILABLE,
    MODEL_BUSY, LIMIT_REACHED, WAITING_FOR_NETWORK, NETWORK_STILL_UNAVAILABLE)

/** A wait state is its sentence, then its values, each after this mark. The first value of a [timedWaits] one is the epoch ms its clock runs to or from. */
private const val WAIT_VALUE = '\u001E'
private val timedWaits = setOf(WAITING_SINCE, TRY_AGAIN_IN, BUSY_AGAIN_IN, LIMIT_AGAIN_IN, LIMIT_RESETS_AGAIN_IN)
private fun waitKey(line: String): String = line.substringBefore(WAIT_VALUE)
private fun waitState(key: String, vararg values: Any): String = (listOf(key) + values.map(Any::toString)).joinToString(WAIT_VALUE.toString())

/** When this line's countdown ends, in epoch ms; null for a line without one. */
internal fun countdownEnd(line: String): Long? =
    line.split(WAIT_VALUE).getOrNull(1)?.toLongOrNull()?.takeIf { waitKey(line) in timedWaits && waitKey(line) != WAITING_SINCE }

private fun countdownOver(line: String, nowMs: Long): Boolean = countdownEnd(line)?.let { it <= nowMs } == true

/** Whether this line shows a running clock at [nowMs], so it is redrawn each second. A silence counts up; a countdown ends at zero. */
internal fun waitTicks(line: String, nowMs: Long = System.currentTimeMillis()): Boolean = waitKey(line) in timedWaits && !countdownOver(line, nowMs)

/** What the header says of a wait with a clock: its reason alone, a still line that fits. The reply line under the messages carries the clock. */
internal fun headerWaitLine(line: String): String = when (waitKey(line)) {
    BUSY_AGAIN_IN -> MODEL_BUSY
    LIMIT_AGAIN_IN, LIMIT_RESETS_AGAIN_IN -> LIMIT_REACHED
    WAITING_SINCE, TRY_AGAIN_IN -> WAITING_FOR_MODEL
    else -> line
}

/** A wait state as the owner reads it at [nowMs]: its translated sentence with its percent or its clock. Null for any other line. */
internal fun waitStateText(line: String, translate: (String) -> String, nowMs: Long): String? {
    val parts = line.split(WAIT_VALUE)
    if (parts[0] !in WaitStrings) return null
    var value = parts.getOrNull(1).orEmpty()
    if (parts[0] in timedWaits) {
        // Hermes' next word can be long after the countdown: by then the phone waits for the model, not for "0:00".
        if (countdownOver(line, nowMs)) return translate(WAITING_FOR_MODEL)
        val at = value.toLongOrNull() ?: nowMs
        val seconds = (if (parts[0] == WAITING_SINCE) (nowMs - at) / 1000 else (at - nowMs + 999) / 1000).coerceAtLeast(0)
        value = "%d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60)
    }
    val reset = resetPart.replace(parts.getOrNull(2).orEmpty()) { translate(resetUnits.getValue(it.groupValues[2].lowercase(Locale.ROOT))).replace("{0}", it.groupValues[1]) }
    return translate(parts[0]).replace("{0}", value).replace("{1}", reset)
}

/** Hermes' "~2h 10m" in the app's own short units. */
private val resetPart = Regex("(\\d+(?:\\.\\d+)?)([smhd])", RegexOption.IGNORE_CASE)
private val resetUnits = mapOf("s" to "{0} s", "m" to "{0} min", "h" to "{0} h", "d" to "{0} d")

/** Hermes' own log marks in front of a printed or status line: emoji and box glyphs, and a helper's `[subagent-N]` prefix (agent.log_prefix). */
private val logMarks = Regex("^(?:\\[subagent-\\d+\\]|[\\s\\p{So}\\p{Mn}\\p{Cf}\\x{2139}\\x{1F3FB}-\\x{1F3FF}])+")
internal fun bareStatusLine(line: String): String = logMarks.replace(line, "").trim()

/** A raw Hermes wait or the concise state it became, including across a saved-frame restore. */
internal fun phoneWaitState(line: String): Boolean = hermesWaitLine(line) || waitKey(line) in WaitStrings

private val waitingOnModel = Regex("^⏳\\s+(?:still\\s+)?waiting\\s+on\\s+(?!provider\\b|the\\s+provider\\b)", RegexOption.IGNORE_CASE)
private val stopHint = Regex("\\s*;?\\s*(?:press\\s+Esc\\s+to\\s+stop|cancel\\s+the\\s+request\\s+to\\s+stop|send\\s+/stop\\s+to\\s+cancel)\\s*$", RegexOption.IGNORE_CASE)

// Hermes' own wait sentences, without their glyph: agent/chat_completion_local.py, turn_recovery.py, turn_recovery_autorecover.py,
// turn_empty_response.py, chat_completion_wait_notice.py, chat_completion_stream_monitor.py and turn_truncation.py.
private val loading = Regex("^loading .+ into memory — ([\\d.]+)%")
private val reading = Regex("^processing prompt(?: — (\\d+)%)?")
private val retryIn = Regex("(?:retrying(?: automatically)?(?: \\(\\d+/\\d+\\))? in|waiting) (\\d+(?:\\.\\d+)?)s\\b", RegexOption.IGNORE_CASE)
private val resetsIn = Regex("resets in (~\\d+(?:\\.\\d+)?[smhd](?: \\d+m)?)", RegexOption.IGNORE_CASE)
private val silentFor = Regex("^(?:still )?waiting on .+? — \\D*?(\\d+)s\\b")

private fun knownWait(said: String, nowMs: Long): String? {
    loading.find(said)?.let { return waitState(LOADING_MODEL, it.groupValues[1]) }
    reading.find(said)?.let { return it.groupValues[1].let { share -> if (share.isEmpty()) READING_CHAT else waitState(READING_CHAT_SHARE, share) } }
    // Before the silence: "waiting on provider — retrying in 15s" is a countdown, not a silence of 15 s.
    retryIn.find(said)?.let { found ->
        // shortcut: the countdown starts when the frame arrives, so a replayed frame starts it again; take Hermes' own deadline once it sends one.
        val until = nowMs + (found.groupValues[1].toDouble() * 1000).toLong()
        val reset = resetsIn.find(said)?.groupValues?.get(1)
        return when {
            reset != null -> waitState(LIMIT_RESETS_AGAIN_IN, until, reset)
            said.startsWith("rate limited", ignoreCase = true) -> waitState(LIMIT_AGAIN_IN, until)
            listOf("busy", "overloaded", "unavailable").any { it in said } -> waitState(BUSY_AGAIN_IN, until)
            else -> waitState(TRY_AGAIN_IN, until)
        }
    }
    silentFor.find(said)?.let { return waitState(WAITING_SINCE, nowMs - it.groupValues[1].toLong() * 1000) }
    return when {
        said.startsWith("Waiting for network") -> WAITING_FOR_NETWORK
        said.startsWith("Network back") -> ""
        said.startsWith("Network wait limit reached") -> NETWORK_STILL_UNAVAILABLE
        (said.startsWith("no response from provider") || said.startsWith("no output from provider")) && "reconnecting" in said -> RECONNECTING_TO_MODEL
        said.startsWith("model stuck on internal reasoning") -> SWITCHING_TO_BACKUP
        said.startsWith("model returned reasoning with no final answer") -> ASKING_TO_FINISH
        said.startsWith("Automatic recovery gave up") -> MODEL_STILL_UNAVAILABLE
        else -> null
    }
}

/** Hermes' wait line as the owner reads it: each wait Beacon knows is a short state; an unknown one keeps its meaning. */
internal fun phoneWaitLine(line: String, nowMs: Long = System.currentTimeMillis()): String {
    if (waitKey(line) in WaitStrings) return line
    val trimmed = line.trim()
    if (hermesWaitLine(trimmed)) knownWait(bareStatusLine(trimmed), nowMs)?.let { return it }
    val withoutHint = stopHint.replace(trimmed, "")
    if (withoutHint != trimmed && waitingOnModel.containsMatchIn(withoutHint)) return WAITING_FOR_MODEL
    return plainWaitLine(withoutHint)
}

/** A `status.update` line: a wait Beacon knows as its state, any other line without Hermes' log marks. */
internal fun phoneStatusLine(line: String): String {
    val wait = phoneWaitLine(line)
    return when {
        wait.isEmpty() -> ""
        waitKey(wait) in WaitStrings -> wait
        else -> bareStatusLine(line).ifBlank { line }
    }
}
