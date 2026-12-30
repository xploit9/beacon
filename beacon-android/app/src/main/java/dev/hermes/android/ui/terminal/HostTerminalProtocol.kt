package dev.hermes.android.ui.terminal

import org.json.JSONObject

internal const val HERMES_TERMINAL_META_PREFIX = "\u0000HERMES_TERMINAL_META:"
internal val HOST_TERMINAL_TOKEN = Regex("^[A-Za-z0-9_-]{43}$")
internal val HOST_TERMINAL_TICKET = Regex("^[A-Za-z0-9_-]{20,256}$")

internal data class HostTerminalStart(
    val terminalId: String,
    val reconnected: Boolean,
    val truncated: Boolean,
    val shell: String,
)

internal data class HostTerminalClosed(val terminalId: String)

private fun JSONObject.optionalBoolean(key: String, default: Boolean): Boolean? =
    if (!has(key) || isNull(key)) default else opt(key) as? Boolean

private fun parseMetadata(text: String): JSONObject? {
    if (!text.startsWith(HERMES_TERMINAL_META_PREFIX)) return null
    return runCatching { JSONObject(text.removePrefix(HERMES_TERMINAL_META_PREFIX)) }.getOrNull()
}

internal fun parseHostTerminalStart(text: String): HostTerminalStart? {
    val obj = parseMetadata(text) ?: return null
    if (obj.has("closed") && obj.opt("closed") != false) return null
    val shell = obj.opt("shell") as? String ?: return null
    if (shell.isBlank()) return null
    val terminalId = obj.opt("terminalId") as? String ?: return null
    if (!HOST_TERMINAL_TOKEN.matches(terminalId)) return null
    val reconnected = obj.optionalBoolean("reconnected", false) ?: return null
    val truncated = obj.optionalBoolean("truncated", false) ?: return null
    return HostTerminalStart(terminalId, reconnected, truncated, shell.trim().take(80))
}

internal fun parseHostTerminalClosed(text: String): HostTerminalClosed? {
    val obj = parseMetadata(text) ?: return null
    if (obj.opt("closed") != true) return null
    val terminalId = obj.opt("terminalId") as? String ?: return null
    if (!HOST_TERMINAL_TOKEN.matches(terminalId)) return null
    return HostTerminalClosed(terminalId)
}

internal fun hostTerminalTicketQuery(profile: String): Map<String, String> = mapOf("beacon_profile" to profile)

internal fun hostTerminalTicketBody(query: Map<String, String>): JSONObject = JSONObject().apply {
    query["cols"]?.toIntOrNull()?.let { put("cols", it.coerceIn(2, 2_000)) }
    query["rows"]?.toIntOrNull()?.let { put("rows", it.coerceIn(2, 1_000)) }
    val attach = query["attach"]?.takeIf(HOST_TERMINAL_TOKEN::matches)
    if (attach != null) {
        put("attach", attach)
        if (query["action"] == "close") put("action", "close")
    }
}

private fun clampCols(cols: Int): Int = cols.coerceIn(2, 2_000)
private fun clampRows(rows: Int): Int = rows.coerceIn(2, 1_000)

internal fun hostTerminalDialQuery(profile: String, cols: Int, rows: Int, attach: String? = null): Map<String, String> {
    val query = linkedMapOf("cols" to clampCols(cols).toString(), "rows" to clampRows(rows).toString())
    if (profile.isNotBlank()) query["profile"] = profile
    if (!attach.isNullOrBlank() && HOST_TERMINAL_TOKEN.matches(attach)) query["attach"] = attach
    return query
}

internal fun hostTerminalResizeFrame(cols: Int, rows: Int): String =
    "\u001b[RESIZE:" + clampCols(cols) + ";" + clampRows(rows) + "]"

internal fun hostTerminalResumeFrames(cols: Int, rows: Int, truncated: Boolean): List<String> {
    val safeCols = clampCols(cols)
    val safeRows = clampRows(rows)
    if (!truncated) return listOf(hostTerminalResizeFrame(safeCols, safeRows))
    val firstRows = maxOf(1, safeRows - 1)
    return listOf(
        "\u001b[RESIZE:" + safeCols + ";" + firstRows + "]",
        "\u001b[RESIZE:" + safeCols + ";" + safeRows + "]",
    )
}

internal enum class HostTerminalKey { Ctrl, Esc, Tab, Left, Up, Down, Right, Copy, Paste }

internal val hostTerminalKeyOrder = listOf(
    HostTerminalKey.Ctrl, HostTerminalKey.Esc, HostTerminalKey.Tab,
    HostTerminalKey.Left, HostTerminalKey.Up, HostTerminalKey.Down, HostTerminalKey.Right,
    HostTerminalKey.Copy, HostTerminalKey.Paste,
)

internal fun hostTerminalKeySequence(key: HostTerminalKey): String? = when (key) {
    HostTerminalKey.Esc -> "\u001b"
    HostTerminalKey.Tab -> "\t"
    HostTerminalKey.Up -> "\u001b[A"
    HostTerminalKey.Down -> "\u001b[B"
    HostTerminalKey.Right -> "\u001b[C"
    HostTerminalKey.Left -> "\u001b[D"
    HostTerminalKey.Ctrl, HostTerminalKey.Copy, HostTerminalKey.Paste -> null
}

internal fun hostTerminalCtrlInput(data: String, ctrlArmed: Boolean): String {
    if (!ctrlArmed || data.length != 1) return data
    val raw = data[0]
    val upper = if (raw in 'a'..'z') raw.uppercaseChar() else raw
    val converted = if (upper in '@'..'_') (upper.code - '@'.code).toChar() else raw
    return converted.toString()
}

internal fun hostTerminalKeyColumns(widthDp: Float, labelDp: Float = 0f): Int {
    val maximum = if (widthDp >= 520f) 9 else 5
    return ((widthDp - 12f) / maxOf(52f, labelDp + 16f)).toInt().coerceIn(1, maximum)
}

internal enum class HostTerminalOutcome { TakenOver, Disconnected, Capacity, Ended, Expired, Closed, SignedOut, Unsupported, WebAccessOn, Unavailable }

internal fun hostTerminalCloseOutcome(code: Int, reason: String): HostTerminalOutcome = when {
    code == 1013 -> HostTerminalOutcome.Capacity
    code == 4409 -> HostTerminalOutcome.TakenOver
    code == 1001 || code == 1011 || code == 1012 -> HostTerminalOutcome.Disconnected
    code == 4401 -> HostTerminalOutcome.SignedOut
    code == 4410 && reason.contains("Process exited", ignoreCase = true) -> HostTerminalOutcome.Ended
    code == 4410 -> HostTerminalOutcome.Expired
    else -> HostTerminalOutcome.Unavailable
}
