package dev.hermes.android.data

import dev.hermes.android.core.string
import org.json.JSONObject

internal const val DOCTOR_ACTION = "doctor"
internal const val SECURITY_AUDIT_ACTION = "security-audit"
internal const val CHECKPOINT_PRUNE_ACTION = "checkpoints-prune"
internal const val BACKUP_ACTION = "backup"
internal const val GATEWAY_RESTART_ACTION = "gateway-restart"

internal val serverActionNames = setOf(DOCTOR_ACTION, SECURITY_AUDIT_ACTION, CHECKPOINT_PRUNE_ACTION, BACKUP_ACTION, GATEWAY_RESTART_ACTION)
internal const val ServerActionOutputLines = 24
internal const val ServerActionStatusLines = 500

internal fun serverActionNameForPath(path: String): String = when (path) {
    "/api/ops/doctor" -> DOCTOR_ACTION
    "/api/ops/security-audit" -> SECURITY_AUDIT_ACTION
    "/api/ops/checkpoints/prune" -> CHECKPOINT_PRUNE_ACTION
    "/api/ops/backup" -> BACKUP_ACTION
    "/api/gateway/restart" -> GATEWAY_RESTART_ACTION
    else -> ""
}

/** One Hermes background action, from its spawn receipt through the lines its status endpoint returns. */
data class NativeServerActionRun(
    val name: String = "",
    val pid: Int = 0,
    val busy: Boolean = false,
    val running: Boolean = false,
    val exitCode: Int? = null,
    val lines: List<String> = emptyList(),
    val archive: String = "",
    val error: String = "",
    val alreadyRunning: Boolean = false,
    val logsOnly: Boolean = false,
    val timedOut: Boolean = false,
    /** 509: a scheduled job holds the restart; the same ask again, forced, goes past it. */
    val scheduledJob: Boolean = false,
) {
    val accepted: Boolean get() = name.isNotBlank()
    val succeeded: Boolean get() = accepted && !busy && !running && exitCode == 0 && error.isBlank()
    val hasResult: Boolean get() = accepted || alreadyRunning || error.isNotBlank()
}

internal fun actionResponseLines(response: JSONObject): List<String> {
    val rows = response.optJSONArray("lines") ?: return emptyList()
    return (0 until rows.length()).mapNotNull { rows.opt(it) as? String }
}

/** The lines after the last start marker of [name], or null when the tail carries no marker for it. Earlier runs in the shared log are never part of this slice. */
internal fun actionLogLines(name: String, lines: List<String>): List<String>? {
    val marker = "=== $name started "
    val start = lines.indexOfLast { it.startsWith(marker) }
    return if (start < 0) null else lines.drop(start + 1)
}

internal fun parseServerActionStart(response: JSONObject): NativeServerActionRun {
    val name = response.string("name")
    if (!response.optBoolean("ok") || name !in serverActionNames) return NativeServerActionRun(error = "Hermes couldn't do that. Try again.")
    return NativeServerActionRun(name = name, pid = response.optInt("pid"), busy = true, running = true, archive = response.string("archive"))
}

internal fun parseServerActionStatus(previous: NativeServerActionRun, response: JSONObject): NativeServerActionRun {
    val reported = response.string("name")
    if (reported != previous.name) return previous.copy(busy = false, running = false, lines = emptyList(), error = "Hermes couldn't do that. Try again.", logsOnly = true)
    val running = response.optBoolean("running")
    val pid = response.optInt("pid")
    if (previous.pid > 0 && pid != previous.pid) {
        return if (running) previous.copy(pid = pid, busy = false, running = false, exitCode = null, lines = emptyList(), error = "", alreadyRunning = true, logsOnly = false)
        else previous.copy(busy = false, running = false, lines = emptyList(), error = "Hermes couldn't do that. Try again.", logsOnly = true)
    }
    val exitCode = if (response.has("exit_code") && !response.isNull("exit_code")) response.optInt("exit_code") else null
    val lines = actionLogLines(reported, actionResponseLines(response))
    return previous.copy(
        busy = running, running = running, exitCode = exitCode,
        lines = lines.orEmpty(), logsOnly = previous.logsOnly || lines == null,
        error = "",
    )
}

internal fun serverActionAfterTimeout(run: NativeServerActionRun): NativeServerActionRun =
    run.copy(
        busy = false, running = false, timedOut = true,
        error = if (run.name == GATEWAY_RESTART_ACTION) "Didn't come back" else "Hermes took too long",
    )

internal fun serverActionFailureText(error: Throwable): String =
    if (error is ApiFailure && error.status == 404) "Not available on this Hermes" else appErrorText(error)

/**
 * What the owner reads after a gateway restart that ended badly: one sentence, never the wall of output Hermes prints, whose last
 * line is often a developer note about profiles and multiplexing. A refusal ends with no error text at all, hence the last branch.
 */
internal fun gatewayRestartNotice(run: NativeServerActionRun): String = when {
    run.alreadyRunning -> "Hermes is restarting. Try again in a moment."
    // Nothing was asked yet (or Hermes never answered at all): there is no restart to comment on.
    !run.hasResult -> ""
    run.error.isNotBlank() -> run.error
    run.succeeded || run.timedOut -> ""
    else -> "Hermes couldn't do that. Try again."
}

internal fun backupArchiveName(archive: String): String =
    archive.trim().substringAfterLast('/').substringAfterLast('\\').takeIf(String::isNotBlank) ?: "hermes-backup.zip"
