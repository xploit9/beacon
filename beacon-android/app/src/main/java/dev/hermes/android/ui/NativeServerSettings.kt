@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.ScrollState
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Send
import dev.hermes.android.LogPageLines
import dev.hermes.android.canRetryUpdate
import dev.hermes.android.logHistoryLevel
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.ConnectionDoctorReport
import dev.hermes.android.data.ConnectionDoctorStage
import dev.hermes.android.data.ConnectionDoctorStatus
import dev.hermes.android.data.NativeCheckpoint
import dev.hermes.android.data.NativeComponent
import dev.hermes.android.data.NativePlatform
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.data.PhoneMeasurement
import dev.hermes.android.data.PhoneMetrics
import dev.hermes.android.data.ServerLogEntry
import dev.hermes.android.data.correlatedUpdateReceipt
import dev.hermes.android.data.parseServerLogLine
import kotlinx.coroutines.delay
import org.json.JSONObject
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.hermes.android.BeaconViewModel

/** Log files the Logs page can show. The chip labels are translated; these ids are what the server is asked for. */
internal val serverLogFiles = listOf("errors", "agent", "gateway", "gui", "desktop", "mcp")

/** Overall health: ok is healthy, degraded needs attention, anything else (including a failed load) is an error. */
internal fun serverHealthStatus(overall: String, loading: Boolean): SettingsStatus = when {
    overall == "ok" -> SettingsStatus.Ok
    overall == "degraded" -> SettingsStatus.Attention
    overall.isBlank() && loading -> SettingsStatus.Working
    else -> SettingsStatus.Error
}

/** The same verdict, with Hermes' own stale heartbeat counting as attention: a wedged housekeeping loop is not "healthy". */
internal fun serverHealthVerdict(overall: String, loading: Boolean, stale: Boolean): SettingsStatus =
    serverHealthStatus(overall, loading).let { if (stale && it == SettingsStatus.Ok) SettingsStatus.Attention else it }

/** 386: the verdict once Hermes has said how it is, for the Settings row and its search. Until then null: not known is no fault. */
internal fun knownServerHealth(overall: String, stale: Boolean = false): SettingsStatus? =
    if (overall.isBlank()) null else serverHealthVerdict(overall, false, stale)

/**
 * Hermes re-stamps `gateway_state.json` every 60 s from its housekeeping thread and calls the record stale at 120 s
 * (gateway/status.py:1186-1188), so that is the beat's own clock, not a number this page invents.
 */
internal const val ServerBeatStaleSeconds = 120

/**
 * Whole seconds since Hermes' last beat, from the one clock allowed to say so. Its own stale figure wins, because a stamp past its TTL
 * is exactly the case Hermes reports. Beyond that only a stamp read on this visit may be aged, and only to print its age: a stamp that
 * came out of the phone's cache has no age to show, since ten minutes after the last visit that arithmetic would describe a beat the
 * phone has not heard.
 */
internal fun serverBeatAge(state: NativeServerState, now: Long): Long? {
    if (state.beatStale >= 0) return state.beatStale.toLong()
    if (!state.beatLive) return null
    val stamped = dev.hermes.android.core.hermesStampMillis(state.beatAt)
    if (stamped <= 0L || now <= 0L) return null
    return agoSecondsBetween(now, stamped)
}

/**
 * Stale only when Hermes says so. It sets `gateway_heartbeat_stale_s` exactly when its own 120 s TTL has passed and the record still
 * claims a running gateway (web_routers/status.py:415, gateway/status.py:1188-1204), which is the case it reports and the one the
 * phone must not recompute: a stamp cached on an earlier visit would age into a false amber minutes later in a live process.
 */
internal fun serverBeatStale(state: NativeServerState): Boolean = state.beatStale >= 0

/** 380: Hermes stopped answering altogether: the last read failed and the beat it gave is past its own stale line. A working read never turns stale by the phone's clock. */
internal fun serverBeatLost(readFailed: Boolean, age: Long?): Boolean = readFailed && age != null && age > ServerBeatStaleSeconds

/**
 * Whether the hero's second line is the beat's at all. "No beat yet" is Hermes saying it sent no stamp, never this phone being unable
 * to age one it has: a cached answer, or a rebind whose stamp is carried rather than re-read, keeps the version line below instead
 * (Root's re-review of 75bd7889, Should 2).
 */
internal fun serverBeatSaid(age: Long?, asked: Boolean, beatAt: String): Boolean = age != null || (asked && beatAt.isBlank())

/** The ring around the health glyph: full just after a beat and drained as the record nears Hermes' own 120 s. */
internal fun serverBeatRing(age: Long?, stale: Boolean): Float = when {
    stale || age == null -> 0f
    else -> (1f - age.toFloat() / ServerBeatStaleSeconds).coerceIn(0f, 1f)
}

/** The beat line's own key, kept pure so a JVM test decides it: an unknown beat says so instead of claiming freshness. */
internal fun serverBeatKey(age: Long?, stale: Boolean): String = when {
    age == null -> "No beat yet"
    stale -> "Beat {0} ago · stale"
    else -> "Beat {0} ago"
}

/** "Beat 4 s ago" under the health title: the freshness the page used to say nothing about, in the app's own unit. */
@Composable internal fun serverAgeWords(seconds: Long): String {
    val words = agoSeconds(seconds)
    return uiText(agoFigure(words)).replace("{0}", words.count.toString())
}

@Composable internal fun serverBeatText(age: Long?, stale: Boolean): String =
    uiText(serverBeatKey(age, stale)).replace("{0}", age?.let { serverAgeWords(it) }.orEmpty())

/** `release_date` is `2026.9.24` in Hermes' own source (hermes_cli/__init__.py:5), so it is read as that, not as ISO. */
internal fun serverReleaseDays(releaseAt: String, now: Long): Long? {
    val parts = releaseAt.trim().split(".").mapNotNull { it.toIntOrNull() }
    if (parts.size != 3 || now <= 0L) return null
    val released = runCatching { java.time.LocalDate.of(parts[0], parts[1], parts[2]) }.getOrNull() ?: return null
    val today = runCatching { java.time.Instant.ofEpochMilli(now).atZone(java.time.ZoneOffset.UTC).toLocalDate() }.getOrNull() ?: return null
    return java.time.temporal.ChronoUnit.DAYS.between(released, today).coerceAtLeast(0L)
}

/** The version chip: what this Hermes is, and how long ago it was built; a release Hermes never dated keeps the bare name. */
@Composable internal fun serverVersionChip(version: String?, days: Long?): String {
    val named = serverHealthVersion(version.orEmpty()) ?: return ""
    if (days == null) return uiText("Hermes {0}").replace("{0}", named)
    return uiText("v{0} · {1} old").replace("{0}", named).replace("{1}", serverAgeWords(days * 86_400L))
}

/** What a chip's dot stands for, in Hermes' own words: the state it reports, when it last changed, and the error it logged. */
@Composable internal fun serverPlatformDetail(platform: NativePlatform, now: Long): String {
    val state = serverStateText(platform.state.ifBlank { "unknown" })
    val changed = dev.hermes.android.core.hermesStampMillis(platform.changedAt).takeIf { it > 0L && now > 0L }
        ?.let { serverAgeWords(agoSecondsBetween(now, it)) }
    val words = listOfNotNull(state, changed?.let { uiText("{0} ago").replace("{0}", it) }, platform.error.takeIf { it.isNotBlank() })
    return words.joinDots()
}

/** The chip's 6 dp state dot; a state Hermes does not name draws no dot at all. */
@Composable internal fun PlatformDot(ink: SettingsStatus) {
    val colour = rememberSettingsStatusPalette().ink(ink)
    Box(Modifier.size(6.dp).clip(CircleShape).background(colour).testTag("server-platform-dot-${ink.name}"))
}

/** One platform's state as the chip's dot: sage connected, amber on the way or retrying, error fatal, grey switched off; no dot for an unknown word. */
internal fun serverPlatformStatus(raw: String): SettingsStatus? = when (raw.trim().lowercase()) {
    "connected", "connected_degraded" -> SettingsStatus.Ok
    "connecting", "retrying", "starting" -> SettingsStatus.Attention
    "fatal", "error", "failed" -> SettingsStatus.Error
    "disabled", "disconnected", "paused", "stopped", "off" -> SettingsStatus.Off
    else -> null
}

/** The platform's name as people write it: `telegram` and `msgraph` are Hermes' own ids, not words. Another profile's (`work:phone`) names its profile. */
internal fun serverPlatformName(raw: String): String {
    val name = when (val key = raw.trim().substringAfterLast(':').lowercase()) {
        "msgraph", "msgraph_webhook" -> "Microsoft 365"
        "api_server" -> "API"
        "" -> return raw.trim()
        else -> key.replaceFirstChar { it.uppercase() }
    }
    return listOf(name, readableProfileId(raw.trim().substringBeforeLast(':', ""))).filter(String::isNotBlank).joinDots()
}

/** The presence line: the turns Hermes is running right now, or a quiet Idle. */
internal const val ServerActiveLabel = "Active agents"

/**
 * 382: presence is what is running, not what was recently read. Hermes' `active_agents` counts the turns in flight
 * (status.py:664); `active_sessions` counted chats touched in the last 300 s, so a chat answered four minutes ago read as
 * "working" while nothing was. A count Hermes never sent (-1) draws no row at all.
 */
internal fun serverActiveKey(activeAgents: Int): String? = when {
    activeAgents < 0 -> null
    activeAgents == 0 -> "Idle"
    else -> "{n} chats working"
}

/**
 * "2 chats working" while Hermes is busy; "Idle" with no number when it is not. The count goes through the app's own plural
 * forms, so one working chat is not "1 chats" in any of the sixteen languages. An unread count says nothing at all.
 */
@Composable internal fun serverActiveText(activeAgents: Int): String {
    val key = serverActiveKey(activeAgents) ?: return ""
    if (activeAgents == 0) return uiText(key)
    return pluralTextLookup()(key, activeAgents)
}

/** The connection line between this phone and Hermes: the round trip decides its ink, at the thresholds the row names. */
internal enum class LinkInk { Fresh, Slow, Broken, Unknown }
internal fun connectionLinkInk(millis: Long?, broken: Boolean): LinkInk = when {
    broken -> LinkInk.Broken
    millis == null -> LinkInk.Unknown
    millis > 800 -> LinkInk.Slow
    else -> LinkInk.Fresh
}

/** The short pill word of an overall health state, used by the Settings hub row; the Health page's hero says the longer sentence for the same state. */
internal fun serverHealthWord(status: SettingsStatus): String = when (status) {
    SettingsStatus.Ok -> "Healthy"
    SettingsStatus.Attention -> "Needs attention"
    else -> "Failed"
}

/** A component's raw status word as a pill state. Unknown words are Off and keep their raw word as the label. */
internal fun serverComponentStatus(raw: String): SettingsStatus = when (raw.trim().lowercase()) {
    "ok", "healthy" -> SettingsStatus.Ok
    "degraded", "warn" -> SettingsStatus.Attention
    "error", "down", "failed" -> SettingsStatus.Error
    else -> SettingsStatus.Off
}

/** A version Hermes actually named; "unknown" is the absence of an answer, not a version. */
internal fun serverHealthVersion(version: String): String? =
    version.trim().takeIf { it.isNotBlank() && !it.equals("unknown", true) }

/** Idea 241: the work Hermes' own update status says it is waiting on, with the time it says is left. */
/**
 * [canCancel] is Hermes' own answer that it can stop this update before it writes anything (`can_cancel`). A Hermes older than idea
 * 241's cancel route sends no such field, and then the page offers no Cancel rather than a button that would only 404.
 */
internal data class UpdateWait(val chats: Int, val jobs: Int, val remainingSeconds: Int, val canCancel: Boolean = false) {
    val waiting: Boolean get() = chats + jobs > 0
}

/**
 * Idea 241: what an update's status says it waits for, or null when it is not waiting. Hermes names each unit's kind; a chat, a
 * session and a managed chat are chats, everything else (a cron run, a helper, a process) is a job.
 */
internal fun updateWait(status: JSONObject?): UpdateWait? {
    if (status?.optBoolean("waiting_for_idle") != true) return null
    val work = status.optJSONArray("active_work")
    var chats = 0
    var jobs = 0
    for (index in 0 until (work?.length() ?: 0)) {
        val unit = work?.optJSONObject(index) ?: continue
        if (unit.string("kind") in setOf("chat", "session", "managed")) chats++ else jobs++
    }
    return UpdateWait(chats, jobs, status.optInt("wait_remaining_s", -1), status.optBoolean("can_cancel"))
}

/** Minutes and seconds the way Hermes' own figure reads ("4:10"); a wait with no cap gives no time. */
internal fun updateWaitClock(seconds: Int): String = if (seconds < 0) "" else "%d:%02d".format(java.util.Locale.ROOT, seconds / 60, seconds % 60)

/** Idea 241: "Waiting for 2 chats · 4:10 left", from Hermes' own count and its own remaining seconds. */
@Composable internal fun updateWaitLine(wait: UpdateWait): String {
    val chats = if (wait.chats > 0) pluralTextLookup()("{n} chats", wait.chats) else ""
    val jobs = if (wait.jobs > 0) pluralTextLookup()("{n} jobs", wait.jobs) else ""
    val work = listOf(chats, jobs).filter(String::isNotBlank).joinDots()
    val left = updateWaitClock(wait.remainingSeconds).takeIf(String::isNotBlank)?.let { uiText("{0} left").replace("{0}", it) }.orEmpty()
    val waitingFor = if (work.isBlank()) "" else uiText("Waiting for {0}").replace("{0}", work)
    return listOf(waitingFor, left).filter(String::isNotBlank).joinDots()
}

/** Idea 223: one line per pressure Hermes reports above "ok". Hermes' own words are "ok", "elevated", "critical" and "unknown". */
internal data class ServerPressureLine(val label: String, val disk: Boolean, val status: SettingsStatus)

/** The two pressure names, which reach uiText through [ServerPressureLine.label], so the translation test can see them. */
internal val ServerPressureStrings = listOf("Disk", "Memory")

internal fun serverPressureLines(state: NativeServerState): List<ServerPressureLine> = listOfNotNull(
    serverPressureLine(ServerPressureStrings[0], disk = true, pressure = state.diskPressure),
    serverPressureLine(ServerPressureStrings[1], disk = false, pressure = state.memoryPressure),
)

private fun serverPressureLine(label: String, disk: Boolean, pressure: String): ServerPressureLine? = when (pressure.trim().lowercase()) {
    // Hermes' own set (gateway/status_report/payload.py): "elevated" is the one word above "ok".
    "elevated" -> ServerPressureLine(label, disk, SettingsStatus.Attention)
    "critical" -> ServerPressureLine(label, disk, SettingsStatus.Error)
    // ok, unknown and anything else: no line at all, never a reassuring one.
    else -> null
}

/** A figure in MB as the phone writes a size; under a gigabyte it stays in megabytes. */
internal fun serverFreeSpace(mb: Long, locale: java.util.Locale): String =
    if (mb < 1024) "${settingNumber(mb.toDouble(), locale)} MB"
    // A tenth of a gigabyte is as fine as this line needs: "3.1 GB", never KB-exact noise.
    else "${settingNumber(Math.round(mb / 102.4) / 10.0, locale)} GB"

/** Idea 223: what is left beside a pressure line, or nothing when Hermes gave no figure (the row then shows only its word). */
@Composable internal fun serverPressureValue(line: ServerPressureLine, state: NativeServerState): String {
    val mb = if (line.disk) state.diskFreeMb else state.memoryFreeMb
    if (mb < 0) return ""
    return uiText("{0} free").replace("{0}", serverFreeSpace(mb, uiLocale()))
}

/** A failed or versionless update read is not a confirmed "up to date" answer. */
internal fun serverUpdateCheckFailed(state: NativeServerState): Boolean =
    state.error.isNotBlank() || serverHealthVersion(state.update?.string("current_version").orEmpty()) == null

/** The Server updates hero says "You're up to date": a result was read, no update waits and none is running or being confirmed. */
internal fun serverUpdateIsCurrent(state: NativeServerState): Boolean =
    state.update != null && !serverUpdateCheckFailed(state) && state.update.optBoolean("update_available") != true && !state.applying && state.requestedAt.isBlank() && state.outcome != "running"

/**
 * The Server updates hero's state and copy before [uiText]: [lineArg] fills the version or finish placeholder, [rawLine]
 * carries Hermes' own progress line, and [wait] carries the work an update waits on. A failed check hides the version line.
 */
internal data class ServerUpdateHeroView(
    val status: SettingsStatus,
    val title: String,
    val line: String = "",
    val lineArg: String = "",
    val rawLine: String = "",
    val wait: UpdateWait? = null,
    val retryCheck: Boolean = false,
) {
    val showsLine: Boolean get() = wait != null || rawLine.isNotBlank() || line.isNotBlank()
    val checkLabel: String get() = if (retryCheck) "Try again" else "Check now"
}

/** Fixed hero labels that reach uiText through [ServerUpdateHeroView], so the translation test can see them. */
internal val ServerUpdateHeroStrings = listOf(
    "Server update is running", "Server update completed", "Updated, but some steps need attention",
    "Server update failed", "Server update was refused", "Server update was interrupted", "Not confirmed yet",
    "The update isn't confirmed yet. Reconnect and refresh.", "Finished: {0}", "Checking…", "Couldn't check for updates",
    "Update available", "Current version: {0}", "Update on your computer", "You're up to date", "Try again", "Check now",
)

/** The hero branch for [state], before translation and click handlers. */
internal fun serverUpdateHero(state: NativeServerState): ServerUpdateHeroView {
    val update = state.update
    val outcome = state.outcome
    val running = outcome == "running"
    val requested = state.applying || state.requestedAt.isNotBlank()
    val wait = if (running) updateWait(state.action) else null
    val recent = state.action?.optJSONArray("lines")?.let { array -> (0 until array.length()).map { array.optString(it) }.takeLast(40) }.orEmpty()
    val currentVersion = serverHealthVersion(update?.string("current_version").orEmpty())
    val available = update?.optBoolean("update_available") == true
    val canApplyOnServer = update?.optBoolean("can_apply") == true
    val retryCheck = serverUpdateCheckFailed(state)
    return when {
        running -> ServerUpdateHeroView(
            status = SettingsStatus.Working,
            title = "Server update is running",
            rawLine = if (wait == null) recent.lastOrNull()?.take(240).orEmpty() else "",
            wait = wait,
            retryCheck = retryCheck,
        )
        requested -> {
            val receipt = correlatedUpdateReceipt(state.action, state.receipt, state.requestedActionId, state.requestedAt)
            val finished = receipt?.string("finished_at").orEmpty()
            val unconfirmed = outcome == "unconfirmed"
            ServerUpdateHeroView(
                status = serverOutcomeStatus(outcome),
                title = when (outcome) {
                    "success" -> "Server update completed"
                    "partial" -> "Updated, but some steps need attention"
                    "failed" -> "Server update failed"
                    "refused" -> "Server update was refused"
                    "interrupted" -> "Server update was interrupted"
                    else -> "Not confirmed yet"
                },
                line = if (unconfirmed) "The update isn't confirmed yet. Reconnect and refresh."
                    else if (finished.isNotBlank()) "Finished: {0}" else "",
                lineArg = if (unconfirmed) "" else finished,
                retryCheck = retryCheck,
            )
        }
        retryCheck && !(available && currentVersion != null) -> ServerUpdateHeroView(
            status = if (state.loading) SettingsStatus.Working else SettingsStatus.Off,
            title = if (state.loading) "Checking…" else "Couldn't check for updates",
            retryCheck = true,
        )
        available -> ServerUpdateHeroView(
            status = SettingsStatus.Attention,
            title = "Update available",
            line = if (canApplyOnServer) "Current version: {0}" else "Update on your computer",
            lineArg = if (canApplyOnServer) currentVersion!! else "",
            retryCheck = false,
        )
        else -> ServerUpdateHeroView(
            status = SettingsStatus.Ok,
            title = "You're up to date",
            line = "Current version: {0}",
            lineArg = currentVersion!!,
            retryCheck = false,
        )
    }
}

private val upToDateWords = Regex("""\b(latest version|up[- ]to[- ]date)\b""", RegexOption.IGNORE_CASE)

/** Whether a Hermes sentence only says again what the current-state hero already says. */
internal fun serverMessageRestatesHero(message: String, current: Boolean): Boolean = current && upToDateWords.containsMatchIn(message)

/** The hero state of a confirmed server update outcome; anything not confirmed needs the user's review. */
internal fun serverOutcomeStatus(outcome: String): SettingsStatus = when (outcome) {
    "success" -> SettingsStatus.Ok
    "failed", "refused" -> SettingsStatus.Error
    "running" -> SettingsStatus.Working
    else -> SettingsStatus.Attention
}

/** Whether [page] already holds data, so a reload keeps it on screen with a thin bar instead of a blank page. */
internal fun serverHasCache(page: String, state: NativeServerState): Boolean = (if (serverCheckpointPage(page)) "Session checkpoints" else page) in state.answered || when (page) {
    "System" -> serverHasCache("Health", state) || serverHasCache("Server updates", state)
    "Health" -> state.overall.isNotBlank() || state.version.isNotBlank() || state.components.isNotEmpty()
    "Logs" -> state.logs.isNotEmpty()
    "Server updates" -> state.update != null || state.applying || state.requestedAt.isNotBlank()
    "Session checkpoints", "Rollback checkpoints" -> state.checkpoints.isNotEmpty() || state.checkpointBytes > 0
    else -> false
}

/** The icon of a Hermes component row; every known component has its own glyph, an unknown one uses the memory glyph. */
internal fun serverComponentIcon(name: String): ImageVector = when (name.lowercase()) {
    "gateway" -> Icons.Rounded.Router
    "agent" -> Icons.Rounded.SmartToy
    "dashboard" -> Icons.Rounded.Dashboard
    "storage" -> Icons.Rounded.Storage
    "platforms" -> Icons.Rounded.Hub
    else -> Icons.Rounded.Memory
}

private fun serverLogFileIcon(file: String): ImageVector = when (file) {
    "errors" -> Icons.Rounded.ErrorOutline
    "agent" -> Icons.Rounded.SmartToy
    "gateway" -> Icons.Rounded.Router
    "gui" -> Icons.Rounded.PhoneAndroid
    "desktop" -> Icons.Rounded.DesktopWindows
    else -> Icons.Rounded.Hub
}

@Composable private fun serverLogFileLabel(file: String): String = when (file) {
    "errors" -> uiText("Errors")
    "agent" -> uiText("Agent")
    "gateway" -> uiText("Gateway")
    "gui" -> uiText("App")
    "desktop" -> uiText("Desktop")
    else -> uiText("MCP")
}

/** A Hermes state word ("running") as the phone says it: a known word is translated, any other is capitalised as it arrived. */
@Composable internal fun serverStateText(raw: String): String = when (raw.trim().lowercase()) {
    "running" -> uiText("Running")
    "stopped" -> uiText("Stopped")
    "starting" -> uiText("Starting")
    else -> raw.trim().replaceFirstChar { it.uppercase() }
}

/** A component's name: the four Hermes names are translated, an unknown one shows capitalised. */
@Composable internal fun serverComponentName(raw: String): String = when (raw.trim().lowercase()) {
    "gateway" -> uiText("Gateway")
    "agent" -> uiText("Agent")
    "dashboard" -> uiText("Dashboard")
    "storage" -> uiText("Storage")
    "platforms" -> uiText("Platforms")
    else -> raw.trim().replaceFirstChar { it.uppercase() }
}

private val connectedCounts = Regex("""^(\d+)\s*/\s*(\d+)\s+connected$""")

/** "1 / 1 connected" as its two numbers, or null for any other detail. */
internal fun serverConnectedCounts(detail: String): Pair<Int, Int>? =
    connectedCounts.matchEntire(detail.trim())?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

/** What a component row says under its name: the platform count and the gateway state in the phone's words; any other reason as Hermes sent it. */
@Composable private fun serverComponentDetail(detail: String): String {
    val counts = serverConnectedCounts(detail)
    return when {
        counts != null -> uiText("{0} of {1} connected").replace("{0}", "${counts.first}").replace("{1}", "${counts.second}")
        detail.trim().lowercase() in setOf("running", "stopped", "starting") -> serverStateText(detail)
        else -> detail
    }
}

@Composable private fun serverComponentLabel(status: SettingsStatus, raw: String): String = when (status) {
    SettingsStatus.Ok -> uiText("Healthy")
    SettingsStatus.Attention -> uiText("Needs attention")
    SettingsStatus.Error -> uiText("Failed")
    else -> if (raw.isBlank()) uiText("Not reported") else serverStateText(raw)
}

private fun copyServerText(context: Context, text: String) {
    runCatching { writeClipboardText(context, "Hermes update command", text) }
}

/** The four Server pages. The Header is drawn by NativeServerPage; this is the body, loaded from cache first. */
@Composable fun NativeServerSettings(page: String, state: NativeServerState,
    onCheckUpdate: () -> Unit, onApplyUpdate: () -> Unit, onLogFile: (String) -> Unit, onLogSearch: (String) -> Unit, onReviewUnknown: () -> Unit = {},
    onUpdateNow: () -> Unit = {}, onCancelUpdate: () -> Unit = {},
    sendLogs: Boolean = true, onSendLogs: (Boolean) -> Unit = {}, onSendLogsNow: () -> Unit = {},
    sendLogResult: String = "", sendLogBusy: Boolean = false, onLogLevel: (String) -> Unit = {}, vm: BeaconViewModel? = null,
    pageSettings: (@Composable () -> Unit)? = null) {
    val context = LocalContext.current
    val actionKey = vm?.let { it.client?.scope?.key ?: it.restoredScope()?.key.orEmpty() }.orEmpty()
    val actionScope = rememberCoroutineScope()
    val actions = remember(actionKey, actionScope, vm != null) { if (vm != null) NativeServerActionsState(actionScope) else null }
    // 384: the hour the strip picked, held here so the strip and the rows below it read the same choice.
    var pickedHour by rememberSaveable(page) { mutableIntStateOf(-1) }
    var follow by rememberSaveable(page) { mutableStateOf(false) }
    val pickedLevel = state.logLevel
    val latestState by rememberUpdatedState(state)
    val latestReload by rememberUpdatedState(onCheckUpdate)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(page, follow, state.logFile, state.logSearch, lifecycle) {
        if (page != "Logs" || !follow) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                delay(LogFollowMillis)
                if (!latestState.loading) latestReload()
            }
        }
    }
    // Typing only changes the term; the lines narrow when it pauses, also once the field has scrolled away. Opening the page already read them.
    var searched by remember(page) { mutableStateOf(state.logSearch) }
    LaunchedEffect(page, state.logSearch) {
        if (page != "Logs" || state.logSearch == searched) return@LaunchedEffect
        delay(LogSearchPauseMillis)
        searched = state.logSearch
        latestReload()
    }
    // 380: while the health pages are on screen the beat ages by the second and Hermes is asked again, so a stopped heartbeat shows by itself.
    val clock = remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(page, lifecycle, vm) {
        if (page != "Health" && page != "System") return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var seconds = 0
            while (true) {
                clock.longValue = System.currentTimeMillis()
                // Asked at once on coming back too; while the page's own first read runs, this one does nothing.
                if (seconds % ServerHealthPollSeconds == 0) vm?.phoneSettings?.refreshHealth()
                delay(1_000)
                seconds++
            }
        }
    }
    val beatLost = vm?.phoneSettings?.beatLost?.collectAsStateWithLifecycle()?.value == true
    // 125: the Connection doctor's own check beside the page's reads, again when the account, the connection or the gateway changes.
    // No line until it answered; the old one stays until the new answer is there.
    val ui = vm?.ui?.collectAsStateWithLifecycle()?.value
    var doctor by remember(page, ui?.origin, ui?.owner, ui?.profile) { mutableStateOf<ConnectionDoctorReport?>(null) }
    LaunchedEffect(page, vm, ui?.origin, ui?.owner, ui?.profile, ui?.connected, state.gatewayRunning, beatLost) {
        if (page == "System" && vm != null) doctor = connectionDoctorCheck(vm, context)
    }
    val translate = uiTextLookup()
    val doctorLine = doctor?.let { systemDoctorLine(it, translate) }
    // 384: the strip reads its own longer history. A page given plain state (no ViewModel) has only the lines it was given.
    val read = vm?.phoneSettings?.logHistory?.collectAsStateWithLifecycle()?.value
    // A new search narrows what is already held at once, as Hermes will: line by line.
    val strip = read?.takeIf { it.file == state.logFile && it.level == logHistoryLevel(state.logLevel) }
    val history = if (vm == null) state.logs else remember(read, state.logFile, state.logLevel, state.logSearch) {
        strip?.lines?.filter { it.contains(state.logSearch, ignoreCase = true) }
    }
    // One clock for the chart, the list under it and Copy/Share, so a picked bar is the same hour in all of them.
    val logsNow = remember(state.logs, history) { System.currentTimeMillis() }
    SettingsList(refreshing = state.loading && serverHasCache(page, state), testTag = "server-settings") {
        if (serverCheckpointPage(page) && pageSettings != null) item(key = "server-page-settings") { pageSettings() }
        if (state.error.isNotBlank()) item { ReadErrorRow(state.error, onCheckUpdate, "server-retry", saved = serverHasCache(page, state)) { SettingsSection(testTag = "server-error") { it() } } }
        if (state.notice.isNotBlank() && !(page in setOf("System", "Server updates") && serverMessageRestatesHero(state.notice, serverUpdateIsCurrent(state)))) item { SettingsSection(testTag = "server-notice") { SettingsValueRow(uiText(state.notice), icon = Icons.Rounded.Info) } }
        when (page) {
            "Health" -> serverHealth(context, state, vm, actions, onCheckUpdate, clock, beatLost)
            "System" -> {
                serverHealth(context, state, vm, actions, onCheckUpdate, clock, beatLost, doctorLine)
                serverUpdates(context, state, onCheckUpdate, onApplyUpdate, onReviewUnknown, onUpdateNow, onCancelUpdate, vm?.let { it::askRunningNow })
            }
            "Logs" -> serverLogs(state, onLogFile, onLogSearch, onCheckUpdate, sendLogs, onSendLogs, onSendLogsNow, sendLogResult, sendLogBusy,
                pickedHour = pickedHour, onPickHour = { pickedHour = it }, pickedLevel = pickedLevel, onPickLevel = onLogLevel,
                follow = follow, onFollow = { enabled -> follow = enabled; if (enabled) onCheckUpdate() }, history = history, historyFailed = strip != null && strip.lines == null, now = logsNow)
            "Server updates" -> serverUpdates(context, state, onCheckUpdate, onApplyUpdate, onReviewUnknown, onUpdateNow, onCancelUpdate, vm?.let { it::askRunningNow })
            "Session checkpoints", "Rollback checkpoints" -> serverCheckpoints(context, state, vm, actions, onCheckUpdate)
        }
    }
}

/** A status card's line that opens what it names. */
@Composable private fun HeroLink(text: String, tag: String, onClick: () -> Unit) {
    TextButton(onClick, contentPadding = PaddingValues(0.dp), modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag(tag)) {
        Text(text, Modifier.weight(1f, fill = false))
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp))
    }
}

/** 125: the doctor's result as System's one line: its first failed step by name, else all good. */
internal fun systemDoctorLine(report: ConnectionDoctorReport, words: (String) -> String): String {
    val failed = report.results.firstOrNull { it.status == ConnectionDoctorStatus.Failed }
    val fix = report.fix
    return when {
        failed != null -> "${words(failed.stage.label)}: ${words(failed.line)}"
        // Every step passed but the app is still not connected: the doctor offers a fix, so that is not all good.
        fix != null -> "${words(ConnectionDoctorStage.Connection.label)}: ${words(fix.label)}"
        else -> words("Phone and computer: all good")
    }
}

/** The Session checkpoints page holds the earlier versions of changed files, and is named for that. */
internal fun serverCheckpointPage(page: String): Boolean = page == "Session checkpoints" || page == "Rollback checkpoints"

/** How often the open health page asks Hermes again; it stamps its heartbeat every 60 s and calls it stale at 120 s. */
internal const val ServerHealthPollSeconds = 10

/** The gap between heartbeat ripples in Full motion. */
private const val ServerBeatRippleMillis = 2_000L

private fun LazyListScope.serverHealth(context: Context, state: NativeServerState, vm: BeaconViewModel?, actions: NativeServerActionsState?, onReload: () -> Unit, clock: State<Long>, beatLost: Boolean, doctorLine: String? = null) {
    item {
        // One clock for the whole page, so the ring, the beat line and the version chip never disagree by a recomposition.
        val now = clock.value
        val beatAge = serverBeatAge(state, now)
        // Root's re-review of 75bd7889: "No beat yet" belongs to a Hermes that sent no stamp, not to a stamp this phone cannot age.
        val beatSaid = serverBeatSaid(beatAge, state.asked, state.beatAt)
        val stale = serverBeatStale(state) || serverBeatLost(beatLost, beatAge)
        val status = serverHealthVerdict(state.overall, state.loading, stale)
        // 380: a live, healthy beat ripples from the tile. Full repeats it, Calm plays it once and holds, Still keeps the plain glyph.
        val tier = rememberMotionTier()
        var beats by remember { mutableIntStateOf(0) }
        LaunchedEffect(tier) {
            while (tier.loops()) {
                delay(ServerBeatRippleMillis)
                beats++
            }
        }
        val ink = rememberSettingsStatusPalette().ink(status)
        val ripple: (@Composable () -> Unit)? = if (status == SettingsStatus.Ok && beatAge != null && tier.moments()) {
            { momentRipple(28.dp, trigger = beats, modifier = Modifier.testTag("server-beat-ripple"), color = ink) }
        } else null
        val title = when (status) {
            SettingsStatus.Ok -> uiText("Hermes is healthy")
            SettingsStatus.Attention -> uiText("Some parts of Hermes need attention")
            SettingsStatus.Working -> uiText("Checking…")
            // Idea 79: a title is a title, not a sentence.
            else -> uiText("Health unavailable")
        }
        val version = serverHealthVersion(state.version)
        val chip = serverVersionChip(version, serverReleaseDays(state.releaseAt, now))
        // Nothing to add is no row at all, so the card grows when the doctor answers instead of holding a gap for it.
        val meta: (@Composable FlowRowScope.() -> Unit)? = if (chip.isBlank() && doctorLine == null) null else {
            {
                if (chip.isNotBlank()) SettingsBadge(chip, testTag = "server-version-chip")
                if (doctorLine != null) HeroLink(doctorLine, "server-doctor-line") { vm?.more("Connection doctor") }
            }
        }
        SettingsStatusHero(status, title,
            // Hermes' own stamp is the page's second line: how fresh the reading is, not just that there is one.
            line = if (beatSaid) serverBeatText(beatAge, stale) else if (version == null) uiText("Hermes server") else uiText("Hermes {0}").replace("{0}", version),
            meta = meta,
            ring = if (beatSaid) serverBeatRing(beatAge, stale) else null,
            mark = ripple,
            lineTestTag = "server-beat", testTag = "server-health-hero")
    }
    if (vm != null && actions != null) item(key = "server-health-actions") { NativeHealthChecks(vm, state, actions, onReload) }
    // Hermes' own verdict can read healthy while its log shows a refused write; the newest error is said once, under the verdict.
    if (state.recentError.isNotBlank()) item {
        SettingsSection(testTag = "server-recent-error") {
            SettingsValueRow(label = uiText("Hermes reported an error"), icon = Icons.Rounded.ErrorOutline, value = state.recentError, valueMaxLines = 3, testTag = "server-recent-error-row")
        }
    }
    val components = serverComponentsShown(state.components)
    // 381: one chip per platform Hermes reports, with its own live dot; a tap says the rest in place rather than in a dialog.
    if (state.platforms.isNotEmpty()) item {
        // Kept across Hermes restamping the list at every retry.
        var opened by remember { mutableStateOf("") }
        SettingsSection(title = uiText("Platforms"), testTag = "server-platforms") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(4.dp)) {
                state.platforms.forEach { platform ->
                    val ink = serverPlatformStatus(platform.state)
                    val label = serverPlatformName(platform.name)
                    val detail = serverPlatformDetail(platform, clock.value)
                    FilterChip(selected = opened == platform.name, onClick = { opened = if (opened == platform.name) "" else platform.name },
                        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        leadingIcon = ink?.let { { PlatformDot(it) } },
                        modifier = Modifier.testTag("server-platform-${platform.name}").semantics { contentDescription = detail })
                }
            }
            if (opened.isNotBlank()) state.platforms.firstOrNull { it.name == opened }?.let { platform ->
                SettingsDivider()
                SettingsValueRow(label = serverPlatformName(platform.name), icon = Icons.Rounded.Info, value = serverPlatformDetail(platform, clock.value),
                    valueMaxLines = 3, testTag = "server-platform-detail")
            }
        }
    }
    if (serverHasCache("Health", state)) item {
        SettingsSection(testTag = "server-health-metrics") {
            // One status per row: the Gateway's state is in the tile or in its row below, never in both.
            val gateway = if (state.gatewayState.isBlank()) uiText("Not reported") else serverStateText(state.gatewayState)
            // 324: a running Gateway is a dot, not the word; any other state still says itself.
            val gatewayUp = state.gatewayState.trim().equals("running", ignoreCase = true)
            val gatewayPair = (uiText("Gateway") to if (gatewayUp) "" else gateway).takeIf { serverGatewayMetricShown(components) }
            // 382: a count is not presence; the label says what the number means, and it goes quiet when nothing runs.
            val activePair = (uiText(ServerActiveLabel) to serverActiveText(state.activeAgents)).takeIf { state.activeAgents >= 0 }
            // The dust core belongs under the busy figure only, so it is listed at that figure's own index.
            val visuals: List<@Composable () -> Unit> = buildList {
                if (gatewayPair != null) add { if (gatewayUp) StatusDot(BeaconState.Ok, label = gateway) }
                if (activePair != null) add { if (state.activeAgents > 0) BeaconDustCore(20.dp) }
            }
            val metrics = listOfNotNull(gatewayPair, activePair)
            // 382: the presence figure is a tap; it opens the chat's own Running now sheet, groups and all.
            SettingsMetricRow(metrics, visuals = visuals, metricTapIndex = metrics.lastIndex.takeIf { activePair != null && vm != null },
                tapTag = "server-active-metric", onMetricTap = vm?.let { model -> { model.askRunningNow(state.activeAgents) } })
        }
    }
    // Idea 223: Hermes' own disk and memory pressure, said once, before a turn fails with disk_full. Advisory only: it never turns
    // the verdict above, and a pressure Hermes calls "ok" or does not report draws nothing.
    val pressure = serverPressureLines(state)
    if (pressure.isNotEmpty() || state.searchRebuild >= 0) item {
        SettingsSection(title = uiText("This computer"), testTag = "server-pressure") {
            pressure.forEachIndexed { index, line ->
                if (index > 0) SettingsDivider()
                SettingsValueRow(label = uiText(line.label), icon = if (line.disk) Icons.Rounded.Storage else Icons.Rounded.Memory,
                    value = serverPressureValue(line, state), status = line.status, statusLabel = if (line.status == SettingsStatus.Attention) uiText("Low") else uiText("Very low"),
                    testTag = "server-pressure-${line.label.lowercase()}")
            }
            // Hermes' own progress while it rebuilds its search index; it says nothing once the rebuild is done.
            if (state.searchRebuild >= 0) {
                if (pressure.isNotEmpty()) SettingsDivider()
                SettingsValueRow(label = uiText("Search is catching up · {0}%").replace("{0}", "${state.searchRebuild}"), icon = Icons.Rounded.Search, testTag = "server-search-rebuild")
            }
        }
    }
    if (components.isNotEmpty()) item {
        SettingsSection(title = uiText("Components"), testTag = "server-components") {
            components.forEachIndexed { index, component ->
                if (index > 0) SettingsDivider()
                val status = serverComponentStatus(component.status)
                SettingsValueRow(
                    label = serverComponentName(component.name),
                    icon = serverComponentIcon(component.name),
                    value = if (serverComponentDetailShown(component.detail, status)) serverComponentDetail(component.detail) else "",
                    status = status,
                    statusLabel = serverComponentLabel(status, component.status),
                    testTag = "server-component-${component.name}",
                )
            }
        }
    }
}

/** Hermes' own parts, which are healthy far more often than not; their rows say nothing new while they are. */
private val internalComponents = setOf("gateway", "dashboard", "storage", "agent")

/**
 * The component rows worth showing: the gateway, dashboard, storage and agent rows only when one of them needs attention (the hero already says
 * "healthy"); a row about the outside world (platforms, anything unknown) always stays.
 */
internal fun serverComponentsShown(components: List<NativeComponent>): List<NativeComponent> {
    fun internal(component: NativeComponent) = component.name.trim().lowercase() in internalComponents
    return if (components.any { internal(it) && serverComponentStatus(it.status) != SettingsStatus.Ok }) components else components.filterNot { internal(it) }
}

/** The top tile says the Gateway's state only when no Gateway row below does. */
internal fun serverGatewayMetricShown(shown: List<NativeComponent>): Boolean = shown.none { it.name.trim().equals("gateway", ignoreCase = true) }

/** Restart is offered only when Hermes reports its gateway is not running or its heartbeat has stopped; a healthy gateway is left alone. */
internal fun serverGatewayNeedsRestart(state: NativeServerState): Boolean {
    if (!state.asked || state.loading || state.error.isNotBlank()) return false
    return state.gatewayRunning == false || serverBeatStale(state)
}

private val serverStateWords = setOf("running", "stopped", "starting")

/** A row says its state once: a healthy row's chip already says it, so "Running" beside "Healthy" is left out. Any other detail stays. */
internal fun serverComponentDetailShown(detail: String, status: SettingsStatus): Boolean =
    detail.isNotBlank() && !(status == SettingsStatus.Ok && detail.trim().lowercase() in serverStateWords)

/** Code and log text stays left to right whatever the layout direction: a command or timestamp must not reorder. */
internal fun TextStyle.codeDirection(): TextStyle = copy(textDirection = TextDirection.Ltr, textAlign = TextAlign.Left)

internal fun isProse(extension: String) = extension.trim().lowercase() in setOf("txt", "md", "markdown", "docx")

/** A file's text: in prose each line follows its own first letter, every other kind reads as code. */
internal fun TextStyle.fileDirection(extension: String): TextStyle = if (isProse(extension)) contentDirection() else codeDirection()

/** The side a block of such text begins at, whatever the page's: code at the left, prose where its own first letter does. */
internal fun fileBlockDirection(extension: String, text: CharSequence): LayoutDirection =
    if (isProse(extension)) sideOf(text, LayoutDirection.Ltr) else LayoutDirection.Ltr

/** How far a scrolling chip row fades out at an edge that has more beyond it. */
internal val ChipRowFade = 24.dp

/** A 24 dp fade to fully transparent at each edge of a horizontally scrolling chip row that has more beyond it, so a half-shown chip reads as "scroll" and not as cut off. */
internal fun Modifier.chipRowEdgeFade(scroll: ScrollState): Modifier = graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }.drawWithContent {
    drawContent()
    val fade = ChipRowFade.toPx().coerceAtMost(size.width / 2)
    // The scroll starts at the layout's start edge: the left in a left-to-right layout, the right in Arabic.
    val moreAtStart = scroll.value > 0
    val moreAtEnd = scroll.value < scroll.maxValue
    val moreLeft = if (layoutDirection == LayoutDirection.Rtl) moreAtEnd else moreAtStart
    val moreRight = if (layoutDirection == LayoutDirection.Rtl) moreAtStart else moreAtEnd
    if (moreLeft) drawRect(Brush.horizontalGradient(listOf(Color.Transparent, Color.Black), startX = 0f, endX = fade), Offset.Zero, Size(fade, size.height), blendMode = BlendMode.DstIn)
    if (moreRight) drawRect(Brush.horizontalGradient(listOf(Color.Black, Color.Transparent), startX = size.width - fade, endX = size.width), Offset(size.width - fade, 0f), Size(fade, size.height), blendMode = BlendMode.DstIn)
}

/** Runs a row out across the [padding] its page keeps at each side, to the screen edges; the row's own content padding then sits inside its scroll. */
internal fun Modifier.bleedHorizontally(padding: Dp): Modifier = layout { measurable, constraints ->
    if (!constraints.hasBoundedWidth) {
        val placeable = measurable.measure(constraints)
        return@layout layout(placeable.width, placeable.height) { placeable.place(0, 0) }
    }
    val extra = padding.roundToPx()
    val full = constraints.maxWidth + 2 * extra
    val placeable = measurable.measure(constraints.copy(minWidth = full, maxWidth = full))
    // The page still sees its own column width; the row is drawn and touched across the padding on both sides.
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra, 0) }
}

/** From this text scale the four log filters wrap onto lines instead of scrolling: a chip half out of view at large text hides which logs exist. */
internal fun logFiltersWrap(fontScale: Float): Boolean = isLargeText(fontScale)

@Composable private fun LogFilterChips(state: NativeServerState, onLogFile: (String) -> Unit) {
    LogChipRow("server-log-filters") {
        serverLogFiles.forEach { file ->
            FilterChip(selected = state.logFile == file, onClick = { onLogFile(file) }, enabled = !state.loading,
                label = { Text(serverLogFileLabel(file)) }, leadingIcon = { Icon(serverLogFileIcon(file), null, Modifier.size(18.dp)) },
                modifier = Modifier.heightIn(min = 48.dp))
        }
    }
}

/** How long typing in the log search pauses before the lines are read again. */
internal const val LogSearchPauseMillis = 400L

// --- 383: Hermes' log as rows ---

/** A run of identical lines collapses to one row with ×N; past this the count stops growing rather than lying. */
internal const val LogRepeatMax = 999

/** One drawn row: the line Hermes wrote, how many times it repeated in a run, and the traceback folded under it. */
internal data class ServerLogRow(val entry: ServerLogEntry?, val repeats: Int = 1, val traceback: List<String> = emptyList())

/**
 * 383: Hermes' log lines as rows. A line that starts a record is one row; the indented lines under it are its traceback, kept
 * for the fold; identical consecutive records collapse into one row that says ×N. A continuation with no head is dropped: it
 * belongs to a line the answer cut off.
 */
internal fun serverLogRows(lines: List<String>): List<ServerLogRow> {
    val rows = mutableListOf<ServerLogRow>()
    var index = 0
    while (index < lines.size) {
        val entry = parseServerLogLine(lines[index])
        if (entry == null) { index++; continue }
        var next = index + 1
        val traceback = mutableListOf<String>()
        while (next < lines.size && parseServerLogLine(lines[next]) == null) {
            if (lines[next].isNotBlank()) traceback += lines[next].trim()
            next++
        }
        val last = rows.lastOrNull()
        if (traceback.isEmpty() && last != null && last.traceback.isEmpty() && last.entry.let { it != null && it.level == entry.level && it.source == entry.source && it.message == entry.message }) {
            rows[rows.size - 1] = last.copy(repeats = (last.repeats + 1).coerceAtMost(LogRepeatMax))
        } else rows += ServerLogRow(entry, traceback = traceback)
        index = next
    }
    return rows
}

/**
 * The level's edge: every ERROR is red, as are a fatal or a refused write; a warning is amber, and a routine line keeps the quiet
 * hairline. Hermes logs a dropped poll or one failed tool at ERROR, so an ERROR is still the Logs page's own business: [ServerLogEntry.alarming]
 * stays the narrower word the Health verdict uses, where a routine error must not raise an alarm.
 */
internal fun logLevelStatus(entry: ServerLogEntry?): SettingsStatus = when {
    entry == null -> SettingsStatus.Off
    entry.alarming || entry.level.equals("ERROR", true) -> SettingsStatus.Error
    entry.level.equals("WARNING", true) -> SettingsStatus.Attention
    else -> SettingsStatus.Off
}

/** The hours the strip covers, oldest first. */
internal const val LogStripHours = 24

/**
 * 384: the errors and warnings in each of the last 24 hours, oldest bucket first. Both clocks are Hermes' own: the line's local
 * stamp and the phone's `now`, on the same machine, so no time zone is guessed beyond the one the log was written in. What counts is
 * whatever wears an edge on the page ([logLevelStatus]), so a plain ERROR is never left out of the day it filled.
 */
internal fun logHourBuckets(entries: List<ServerLogEntry>, now: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): List<Int> {
    val buckets = IntArray(LogStripHours)
    entries.forEach { entry ->
        val hour = logHourIndex(entry, now, zone)
        if (hour >= 0 && logLevelStatus(entry) != SettingsStatus.Off) buckets[hour]++
    }
    return buckets.toList()
}

/** The hour a line belongs to, as the strip's own index from the oldest bucket; -1 when it is outside the 24. */
internal fun logHourIndex(entry: ServerLogEntry, now: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): Int {
    if (now <= 0L) return -1
    val latest = java.time.Instant.ofEpochMilli(now).atZone(zone).truncatedTo(java.time.temporal.ChronoUnit.HOURS)
    val at = entry.at.atZone(zone).truncatedTo(java.time.temporal.ChronoUnit.HOURS)
    val hoursAgo = java.time.temporal.ChronoUnit.HOURS.between(at, latest)
    return if (hoursAgo in 0 until LogStripHours.toLong()) LogStripHours - 1 - hoursAgo.toInt() else -1
}

/** 384: the lines a picked hour is read from: the page when it has every marked line of that hour, else the strip's history. */
internal fun logLinesForHour(page: List<String>, history: List<String>, pickedHour: Int, now: Long, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): List<String> {
    if (pickedHour < 0) return page
    val shown = page.toHashSet()
    val missing = history.any { line -> line !in shown && parseServerLogLine(line)?.let { logHourIndex(it, now, zone) } == pickedHour }
    return if (missing) history else page
}

/** A day with nothing to report says so, instead of a strip of 24 empty bars that could be a failed read. */
internal fun logStripQuiet(buckets: List<Int>): Boolean = buckets.all { it == 0 }

/** The strip's tallest bar, never 0, so a bucket of 1 is not as tall as the 24 it is compared with. */
internal fun logStripPeak(buckets: List<Int>): Int = buckets.maxOrNull()?.coerceAtLeast(1) ?: 1

/** The line's own time, so a row says 03:12 and the reader matches it to Hermes' log file. */
internal fun logRowClock(entry: ServerLogEntry): String = "%02d:%02d".format(java.util.Locale.ROOT, entry.at.hour, entry.at.minute)

private fun LazyListScope.serverLogs(state: NativeServerState, onLogFile: (String) -> Unit, onLogSearch: (String) -> Unit, onReload: () -> Unit,
    sendLogs: Boolean = true, onSendLogs: (Boolean) -> Unit = {}, onSendLogsNow: () -> Unit = {},
    sendLogResult: String = "", sendLogBusy: Boolean = false,
    pickedHour: Int = -1, onPickHour: (Int) -> Unit = {},
    pickedLevel: String = "", onPickLevel: (String) -> Unit = {},
    follow: Boolean = false, onFollow: (Boolean) -> Unit = {}, history: List<String>? = null, historyFailed: Boolean = false,
    now: Long = System.currentTimeMillis()) {
    item {
        // The lines come on the first screen, so what is about this phone folds under one row; the switch stays out, where search lands.
        var open by rememberSaveable { mutableStateOf(false) }
        val measured by produceState<PhoneMeasurement?>(null) {
            value = PhoneMetrics.measurement()
        }
        Column(verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
            // Live-testing log, lane applog: one switch and one action, in the owner's own words.
            SettingsSection(testTag = "app-log-controls") {
                SettingsSwitchRow(uiText("Send app logs to Hermes"), sendLogs, onSendLogs, icon = Icons.Rounded.BugReport, testTag = "app-log-switch")
                SettingsDivider()
                val stateText = uiText(if (open) "Expanded" else "Collapsed")
                SettingsNavRow(uiText("Phone log"), { open = !open }, Modifier.semantics { stateDescription = stateText }, icon = Icons.Rounded.PhoneAndroid,
                    minHeight = SettingsKit.RowMinHeight, trailingIcon = if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, testTag = "phone-log-toggle")
                SettingsFoldContent(open = open, onOpen = { open = true }) {
                    SettingsDivider()
                    SettingsActionRow(uiText("Send now"), onSendLogsNow, icon = Icons.AutoMirrored.Rounded.Send, enabled = sendLogs, busy = sendLogBusy,
                        value = if (sendLogResult.isBlank()) "" else uiText(sendLogResult), testTag = "app-log-send-now")
                    SlowSendTraceRows()
                }
            }
            if (open) measured?.let { PhoneMeasurementSection(it) }
        }
    }
    item {
        // Side by side on a wide window, so the lines start a chip row higher.
        BoxWithConstraints {
            // One dp less: two halves that each round up to a whole pixel no longer fit in one row.
            val half = if (maxWidth >= 600.dp) (maxWidth - SettingsKit.SectionGap) / 2 - 1.dp else maxWidth
            FlowRow(horizontalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap), verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) {
                Box(Modifier.width(half)) { LogFilterChips(state, onLogFile) }
                Box(Modifier.width(half)) { LogLevelChips(pickedLevel, onPickLevel) }
            }
        }
    }
    item { SettingsSearchField(state.logSearch, onLogSearch, uiText("Search log entries"), testTag = "server-log-search") }
    item(key = "log-actions") {
        val picked = remember(state.logs, history, pickedHour, now) { logLinesForHour(state.logs, history.orEmpty(), pickedHour, now) }
        NativeLogActions(picked, pickedHour, follow, onFollow)
    }
    item(key = "log-strip") {
        // 384: the strip is a way into the list, so the hour a tap picked lives above both and narrows the rows below it.
        val entries = remember(history) { history.orEmpty().mapNotNull(::parseServerLogLine) }
        // Until the history is read there is no strip: a page of recent lines alone must not claim a quiet day.
        if (history != null && (entries.isNotEmpty() || state.logs.any { parseServerLogLine(it) != null })) {
            LogHourStrip(remember(entries, now) { logHourBuckets(entries, now) }, pickedHour, onPickHour)
        } else if (history == null && !historyFailed && state.logs.isNotEmpty()) SettingsSkeletonRows(1)
    }
    item {
        SettingsSection(testTag = "server-log-lines") {
            val visible = remember(state.logs, history, pickedHour, now) { visibleLogLines(logLinesForHour(state.logs, history.orEmpty(), pickedHour, now), pickedHour, now) }
            // An hour out of the history can hold hundreds of lines; the list stays one page long.
            val drawn = remember(visible) { serverLogRows(visible).takeLast(LogPageLines) }
            when {
                // Log lines are English text with timestamps: in an Arabic layout they keep their left-to-right order, or the punctuation jumps to the front.
                drawn.isNotEmpty() -> LogRows(drawn, follow)
                state.loading && state.logs.isEmpty() && (pickedHour >= 0 || pickedLevel.isNotBlank()) -> SettingsSkeletonRows(3)
                pickedHour >= 0 || pickedLevel.isNotBlank() -> SettingsEmpty(uiText("Nothing matches"), Icons.Rounded.FilterAlt,
                    action = SettingsAction(uiText("Show all"), { onPickHour(-1); onPickLevel("") }))
                state.savedLogCount != null && state.savedLogCount > 0 && state.logSearch.isBlank() && pickedLevel.isBlank() -> SettingsValueRow(uiText("Logs"), value = state.savedLogCount.toString())
                state.loading && !serverHasCache("Logs", state) -> SettingsSkeletonRows(3)
                else -> SettingsEmpty(uiText("No matching log entries."), Icons.Rounded.SearchOff)
            }
        }
    }
}

/**
 * 384: the last 24 hours as 24 bars, oldest at the start, the tallest an error-dense hour. A tap picks that hour and the list
 * below narrows to it; a day with nothing to report says "Quiet day" rather than drawing 24 empty bars.
 */
@Composable private fun LogHourStrip(buckets: List<Int>, picked: Int, onPick: (Int) -> Unit) {
    val ink = rememberSettingsStatusPalette().ink(SettingsStatus.Attention)
    SettingsSection(title = uiText("Last 24 hours"), testTag = "server-log-strip") {
        if (logStripQuiet(buckets)) {
            SettingsValueRow(uiText("Quiet day"), icon = Icons.Rounded.Check, testTag = "server-log-quiet")
        } else {
            val peak = logStripPeak(buckets)
            val plural = pluralTextLookup()
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).height(48.dp),
                verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                buckets.forEachIndexed { index, count ->
                    val selected = index == picked
                    val fraction = if (count == 0) 0.06f else (count.toFloat() / peak).coerceIn(0.12f, 1f)
                    val colour = when {
                        selected -> MaterialTheme.colorScheme.primary
                        count == 0 -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = .55f)
                        else -> ink
                    }
                    // Counted in the phone's own plural forms, not one-versus-other: Arabic, Russian, Polish and Czech need more.
                    val words = plural("{n} marked lines", count)
                    Box(Modifier.weight(1f).fillMaxHeight().clickable(role = Role.Button, onClickLabel = words) { onPick(if (selected) -1 else index) }
                        .semantics { contentDescription = words }.testTag("log-hour-$index"), contentAlignment = Alignment.BottomCenter) {
                        Box(Modifier.fillMaxWidth().fillMaxHeight(fraction).clip(RoundedCornerShape(BeaconCorners.Hair)).background(colour))
                    }
                }
            }
        }
    }
}

/**
 * 383: Hermes' log as rows instead of a wall of text. Each row wears its level as an edge, the hour it was written, the logger
 * that wrote it and one message; a run of identical lines is one row counting xN, and a traceback folds to how many lines it
 * holds so the list stays readable. The text stays selectable, so a line can still be copied.
 */
@Composable private fun LogRows(rows: List<ServerLogRow>, follow: Boolean) {
    val palette = rememberSettingsStatusPalette()
    val reveal = remember { BringIntoViewRequester() }
    LaunchedEffect(rows.lastOrNull(), follow) { if (follow && rows.isNotEmpty()) reveal.bringIntoView() }
    SelectionContainer {
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            Column(Modifier.fillMaxWidth()) {
                rows.forEachIndexed { index, row ->
                    if (index > 0) SettingsDivider()
                    LogRowItem(row, palette, if (index == rows.lastIndex) Modifier.bringIntoViewRequester(reveal) else Modifier)
                }
            }
        }
    }
}

@Composable private fun LogRowItem(row: ServerLogRow, palette: SettingsStatusPalette, modifier: Modifier = Modifier) {
    val entry = row.entry
    val status = logLevelStatus(entry)
    val edge = if (status == SettingsStatus.Off) MaterialTheme.colorScheme.outlineVariant.copy(alpha = .5f) else palette.ink(status)
    var open by remember(row.traceback, entry?.at) { mutableStateOf(false) }
    Row(modifier.fillMaxWidth().height(IntrinsicSize.Min).padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // The level's edge: the one cue that survives a glance down a hundred lines.
        Box(Modifier.width(3.dp).fillMaxHeight().clip(RoundedCornerShape(BeaconCorners.Hair)).background(edge))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(entry?.let(::logRowClock).orEmpty(), style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                if (entry != null && entry.source.isNotBlank()) SettingsBadge(entry.source.take(28), testTag = "log-source")
                if (row.repeats > 1) SettingsBadge("\u00d7${row.repeats}", testTag = "log-repeats")
            }
            Text(entry?.message.orEmpty(), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace).codeDirection())
            if (row.traceback.isNotEmpty()) {
                val label = uiText("Traceback \u00b7 {0} lines").replace("{0}", "${row.traceback.size}")
                TextButton(onClick = { open = !open }, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("log-traceback")) {
                    Text(label)
                    Icon(if (open) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.size(18.dp))
                }
                if (open) Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    row.traceback.forEach { line ->
                        Text(line, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace).codeDirection(),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

private fun LazyListScope.serverUpdates(context: Context, state: NativeServerState,
    onCheckUpdate: () -> Unit, onApplyUpdate: () -> Unit, onReviewUnknown: () -> Unit,
    onUpdateNow: () -> Unit = {}, onCancelUpdate: () -> Unit = {}, onOpenWork: ((Int) -> Unit)? = null) {
    val update = state.update
    val requested = state.applying || state.requestedAt.isNotBlank()
    val running = state.outcome == "running"
    // Idea 241: an update that waits for work says which work and how long Hermes has left.
    val wait = updateWait(state.action)
    val waiting = running && wait != null
    val warnings = state.updateWarnings
    val lines = state.action?.optJSONArray("lines")
    val recent = lines?.let { array -> (0 until array.length()).map { array.optString(it) }.takeLast(40) }.orEmpty()
    val available = update?.optBoolean("update_available") == true
    val canApplyOnServer = update?.optBoolean("can_apply") == true
    val command = update?.string("update_command").orEmpty()
    val message = update?.string("message").orEmpty()
    // The row on top already says that the read failed, and its Retry is this card's own check. An update that is known to wait stays.
    if (state.error.isBlank() || running || requested || available) item {
        val hero = serverUpdateHero(state)
        val title = uiText(hero.title)
        // 241: the waiting line is a way to the work it counts, in the chat list's own Running now.
        val waitingFor = hero.wait?.takeIf { onOpenWork != null && it.waiting }
        val openWork: (@Composable FlowRowScope.() -> Unit)? = waitingFor?.let { work ->
            { HeroLink(updateWaitLine(work), "server-update-line") { onOpenWork?.invoke(work.chats + work.jobs) } }
        }
        val line = when {
            waitingFor != null -> ""
            hero.wait != null -> updateWaitLine(hero.wait)
            hero.rawLine.isNotBlank() -> hero.rawLine
            !hero.showsLine -> ""
            hero.lineArg.isNotBlank() -> uiText(hero.line).replace("{0}", hero.lineArg)
            else -> uiText(hero.line)
        }
        val reviewable = requested && state.outcome == "unconfirmed" && state.canReviewUnknown
        val primary = when {
            // Idea 241: while it waits, Update now is the way past the work, and Cancel is the way out. Both wait for Hermes'
            // answer, so neither can send a second POST (Hermes would answer 409 and that text would land in the notice).
            waiting -> SettingsAction(uiText("Update now"), onUpdateNow, enabled = !state.settling, testTag = "server-update-force")
            running -> null
            reviewable -> SettingsAction(uiText("Check the update"), onReviewUnknown, testTag = "server-review")
            available && canApplyOnServer -> SettingsAction(uiText("Update Hermes"), onApplyUpdate, enabled = state.canApply, testTag = "server-update-apply")
            else -> null
        }
        // Idea 241 fail-open: Cancel exists only when Hermes says it can cancel this update; an older Hermes never sees the button.
        val cancelling = hero.wait?.canCancel == true
        val secondary = if (cancelling) SettingsAction(uiText("Cancel"), onCancelUpdate, enabled = !state.settling, testTag = "server-update-cancel") else if (running || state.error.isNotBlank()) null else SettingsAction(
            uiText(hero.checkLabel),
            onCheckUpdate, enabled = !state.loading && !state.applying, testTag = "server-check")
        SettingsStatusHero(hero.status, title, line = line, meta = openWork, primary = primary, secondary = secondary, lineTestTag = "server-update-line", testTag = "server-update-hero")
    }
    // 385: while Hermes updates, the six steps it runs replace the one moving bar and the last raw log line, and the version
    // chip on top says what it is moving between. The steps stay when the run ends, so a failed one is read and retried there.
    val receipt = correlatedUpdateReceipt(state.action, state.receipt, state.requestedActionId, state.requestedAt)
    if (running || requested && receipt?.rows("stages").orEmpty().isNotEmpty()) item(key = "update-steps") {
        val pair = updateVersionPair(receipt, update)
        SettingsSection(title = uiText("Update steps"), testTag = "server-update-steps-section") {
            if (pair != null) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    SettingsBadge("${pair.first} → ${pair.second}", testTag = "server-update-versions")
                }
                SettingsDivider()
            }
            UpdateSteps(updateSteps(receipt, running), onRetry = onApplyUpdate.takeIf { !running && update?.optBoolean("can_apply") == true }, retryEnabled = state.canRetryUpdate)
        }
    }
    if (state.updateStatusFresh && state.hostBusy && !running) item {
        SettingsSection(testTag = "server-update-busy") { SettingsValueRow(uiText("Hermes is updating. Try again when it's done."), icon = Icons.Rounded.Info) }
    }
    if (warnings.isNotEmpty()) item {
        SettingsSection(testTag = "server-update-warnings") {
            SettingsValueRow(uiText("Some update steps need attention"), icon = Icons.Rounded.Warning)
            Disclosure("Update details", warnings.joinToString("\n\n"))
        }
    }
    if (available && !canApplyOnServer && command.isNotBlank()) item {
        SettingsSection(testTag = "server-update-command") {
            Row(Modifier.padding(start = 16.dp, end = 4.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(command, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace).codeDirection(), maxLines = 2, overflow = TextOverflow.Ellipsis)
                SettingsIconButton(Icons.Rounded.ContentCopy, uiText("Copy"), { copyServerText(context, command) })
            }
        }
    }
    // "You're on the latest version." under a hero that already says "You're up to date" is the same news twice.
    if (message.isNotBlank() && !serverMessageRestatesHero(message, serverUpdateIsCurrent(state))) item {
        SettingsSection(testTag = "server-update-message") { SettingsValueRow(uiText(message), icon = Icons.Rounded.Info) }
    }
    if (requested && recent.isNotEmpty()) item {
        SettingsSection(testTag = "server-update-diagnostics") { Disclosure("Details", recent.joinToString("\n").takeLast(6000), tag = "Update diagnostics") }
    }
}

// --- 385: a Hermes update as steps ---

/** The steps Hermes' own receipt records a stage for, in the order it records them (update_cmd.py:1566, :261, :755, update_completion.py:322-488). */
internal val HermesUpdateSteps = listOf("plan", "snapshot", "apply", "deps", "build", "restart")

/** What one step is doing, as the receipt lets the phone know it. */
internal enum class UpdateStepState { Done, Running, Pending, Failed, Skipped }

/** One step of the update, in Hermes' own order, with the word it is in and, for a failed one, Hermes' reason. */
internal data class UpdateStep(val name: String, val state: UpdateStepState, val reason: String = "")

/** The receipt's follow-up names that belong to a step (hermes_cli/update_receipt.py TAIL_FOLLOWUPS, BUILD_FOLLOWUPS). */
private val updateStepFollowups = mapOf("deps" to setOf("dependencies"), "build" to setOf("build", "launchers", "completion"), "restart" to setOf("gateway_restart"))

/** Why Hermes says [step] failed: its follow-up, the restart's own error, else why the run stopped. */
private fun updateStepReason(receipt: JSONObject?, step: String): String =
    receipt?.rows("followups")?.firstOrNull { it.string("step") in updateStepFollowups[step].orEmpty() }?.string("reason")?.takeIf(String::isNotBlank)
        ?: receipt?.optJSONObject("gateway_restart")?.string("phase_error")?.takeIf { step == "restart" && it.isNotBlank() }
        // Hermes writes its own code here for a plain early stop; that is no reason to read.
        ?: receipt?.string("stop_reason").orEmpty().takeUnless { it.startsWith("sys.exit(") || it == "completed at command boundary" }.orEmpty()

/**
 * 385: Hermes' receipt as the six steps it actually runs. A stage it recorded is done, failed or skipped in Hermes' own
 * outcome word; while the run is going, the first step without a stage is the one being worked on; the rest are pending. A
 * step Hermes never names stays pending rather than being guessed at.
 */
internal fun updateSteps(receipt: JSONObject?, running: Boolean): List<UpdateStep> {
    val stages = receipt?.rows("stages").orEmpty().mapNotNull { row ->
        val name = row.string("name").takeIf(String::isNotBlank) ?: return@mapNotNull null
        name to row.string("outcome")
    }.toMap()
    // Hermes marks a stage when it ENDS, in this order: a run that failed with no stage marked failed stopped in the first one
    // missing. A failed plan or backup never stops the run, so neither counts.
    val stopped = !running && stages.isNotEmpty() && receipt?.string("outcome") in setOf("failed", "interrupted") &&
        stages.none { it.key !in setOf("plan", "snapshot") && it.value == "failed" }
    var reached = false
    return HermesUpdateSteps.map { name ->
        val outcome = stages[name].orEmpty()
        val state = when {
            outcome == "success" -> UpdateStepState.Done
            outcome == "failed" -> UpdateStepState.Failed
            outcome == "skipped" -> UpdateStepState.Skipped
            (running || stopped) && !reached && name !in stages -> { reached = true; if (running) UpdateStepState.Running else UpdateStepState.Failed }
            else -> UpdateStepState.Pending
        }
        UpdateStep(name, state, if (state == UpdateStepState.Failed) updateStepReason(receipt, name) else "")
    }
}

/** The step's own word, so a reader never has to learn Hermes' stage ids. */
internal fun updateStepWord(name: String): String = when (name) {
    "plan" -> "Plan"
    "snapshot" -> "Back up"
    // Hermes' apply stage is the one that fetches and installs the new version (update_cmd.py:755).
    "apply" -> "Download"
    "deps" -> "Dependencies"
    "build" -> "Build"
    "restart" -> "Restart"
    else -> name.replaceFirstChar { it.uppercase() }
}

internal fun updateStepStatus(state: UpdateStepState): SettingsStatus = when (state) {
    UpdateStepState.Done -> SettingsStatus.Ok
    UpdateStepState.Running -> SettingsStatus.Working
    UpdateStepState.Failed -> SettingsStatus.Error
    UpdateStepState.Skipped, UpdateStepState.Pending -> SettingsStatus.Off
}

/** The version Hermes was on before this run and the one it finished on, when both are readable: "0.9.3 → 0.9.4". */
internal fun updateVersionPair(receipt: JSONObject?, update: JSONObject?): Pair<String, String>? {
    fun named(row: JSONObject?, key: String) = row?.optJSONObject(key)?.string("version").orEmpty().takeIf { it.isNotBlank() }
    val from = named(receipt, "pre_update") ?: serverHealthVersion(update?.string("current_version").orEmpty())
    val to = named(receipt, "post_update") ?: serverHealthVersion(update?.string("latest_version").orEmpty())
    return if (from.isNullOrBlank() || to.isNullOrBlank()) null else from to to
}

/**
 * The step Retry sits under: the first failed one that stops a run or leaves it unfinished, else a plan or backup the run ended
 * in. A failed plan or backup that the run went on past gets none.
 */
internal fun retriedStep(steps: List<UpdateStep>): String? =
    (steps.firstOrNull { it.state == UpdateStepState.Failed && it.name !in setOf("plan", "snapshot") }
        ?: steps.lastOrNull { it.state != UpdateStepState.Pending }?.takeIf { it.state == UpdateStepState.Failed })?.name

/** 385: the six steps as the rows of a running or finished update, each with the word it is in and no placeholder. */
@Composable private fun UpdateSteps(steps: List<UpdateStep>, onRetry: (() -> Unit)?, retryEnabled: Boolean) {
    val retried = retriedStep(steps)
    Column(Modifier.fillMaxWidth().testTag("server-update-steps")) {
        steps.forEachIndexed { index, step ->
            if (index > 0) SettingsDivider()
            SettingsValueRow(uiText(updateStepWord(step.name)), value = step.reason, valueMaxLines = 3, icon = when (step.state) {
                UpdateStepState.Done -> Icons.Rounded.Check
                UpdateStepState.Failed -> Icons.Rounded.ErrorOutline
                UpdateStepState.Running -> Icons.Rounded.Sync
                UpdateStepState.Skipped, UpdateStepState.Pending -> Icons.Rounded.Circle
            }, status = updateStepStatus(step.state), statusLabel = uiText(when (step.state) {
                UpdateStepState.Done -> "Done"
                UpdateStepState.Running -> "Running"
                UpdateStepState.Failed -> "Failed"
                UpdateStepState.Skipped -> "Skipped"
                UpdateStepState.Pending -> "Waiting"
            }), testTag = "server-update-step-${step.name}")
            if (step.name == retried && onRetry != null) SettingsActionRow(uiText("Retry"), onRetry, icon = Icons.Rounded.Refresh, enabled = retryEnabled, testTag = "server-update-retry")
        }
    }
}

private fun LazyListScope.serverCheckpoints(context: Context, state: NativeServerState, vm: BeaconViewModel?, actions: NativeServerActionsState?, onReload: () -> Unit) {
    val total = checkpointTotal(state)
    val empty = checkpointIsEmpty(state)
    // 397: nothing saved hides the metric card too: "0 B Stored | 0 Chats" over an empty page is a card about nothing.
    if (!empty && (!state.loading || serverHasCache("Session checkpoints", state))) item {
        SettingsSection(testTag = "server-checkpoint-metrics") {
            SettingsMetricRow(listOf(uiText("Stored") to Formatter.formatShortFileSize(context, total)))
        }
    }
    // 397: one bar of what is on disk, split by store, so the size reads as a shape before it reads as a number. A single store has nothing to compare.
    if (state.checkpoints.size > 1) item(key = "checkpoint-meter") {
        CheckpointMeter(checkpointSegments(state.checkpoints, total), total)
    }
    if (vm != null && actions != null) item(key = "server-backup-actions") { NativeBackupActions(vm, actions, onReload) }
    // A read that failed does not know that nothing is saved.
    if (!failedAndEmpty(state.error, state.checkpoints)) item {
        SettingsSection(testTag = "server-checkpoint-list") {
            when {
                state.checkpoints.isNotEmpty() -> state.checkpoints.forEachIndexed { index, checkpoint ->
                    if (index > 0) SettingsDivider()
                    CheckpointRow(checkpoint, if (state.checkpoints.size > 1) checkpointShare(checkpoint.bytes, total) else 0f, context)
                }
                state.loading && !serverHasCache("Session checkpoints", state) -> SettingsSkeletonRows(3)
                else -> SettingsEmpty(uiText("Nothing saved"), Icons.Rounded.Restore)
            }
        }
    }
}

/** 397: the stored total, from Hermes' own `total_bytes` or the sum of its rows, whichever one it sent. */
internal fun checkpointTotal(state: NativeServerState): Long =
    maxOf(state.checkpointBytes, state.checkpoints.sumOf { it.bytes.coerceAtLeast(0) })

/** 397: a store at no bytes holds no width; a bar with no total at all is not drawn. */
internal fun checkpointShare(bytes: Long, total: Long): Float =
    if (total <= 0L) 0f else (bytes.coerceAtLeast(0).toFloat() / total).coerceIn(0f, 1f)

/** How many stores get their own slice of the meter; a long tail becomes the narrow end of the bar. */
internal const val CheckpointSegmentsMax = 6

/** The stores that earn their own segment: the biggest ones, in size order. */
internal fun checkpointSegments(checkpoints: List<NativeCheckpoint>, total: Long, limit: Int = CheckpointSegmentsMax): List<NativeCheckpoint> =
    checkpoints.filter { it.bytes > 0 && total > 0 }.sortedByDescending { it.bytes }.take(limit)

/** Nothing on disk holds no meter and no metric card, only the one sentence that says so. */
internal fun checkpointIsEmpty(state: NativeServerState): Boolean = checkpointTotal(state) <= 0L && state.checkpoints.isEmpty()

/**
 * 397: the whole of what is stored, one slice per store, in the theme's own inks so the bar is a picture and not a label. Every slice
 * is weighed against [total], the stored figure itself, so the stores the list does not name stay visible as the bar's own track: a
 * meter renormalised over the six biggest would say the whole disk was six stores.
 */
@Composable private fun CheckpointMeter(segments: List<NativeCheckpoint>, total: Long) {
    val scheme = MaterialTheme.colorScheme
    val inks = listOf(scheme.primary, scheme.secondary, scheme.tertiary, scheme.primary.copy(alpha = .62f), scheme.secondary.copy(alpha = .62f), scheme.tertiary.copy(alpha = .62f))
    val shown = segments.sumOf { it.bytes.coerceAtLeast(0L) }
    val rest = (total - shown).coerceAtLeast(0L)
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp).height(12.dp).clip(RoundedCornerShape(BeaconCorners.Chip))
        .background(scheme.surfaceContainerHighest).testTag("server-checkpoint-meter")) {
        segments.forEachIndexed { index, checkpoint ->
            Box(Modifier.weight(checkpoint.bytes.toFloat().coerceAtLeast(1f)).fillMaxHeight().background(inks[index % inks.size]))
        }
        // A Row shares its width in proportion to these weights, so the tail is drawn by holding its own share of the track.
        if (rest > 0L) Spacer(Modifier.weight(rest.toFloat()).fillMaxHeight().testTag("server-checkpoint-rest"))
    }
}

internal fun checkpointLabelKey(session: String): String = if (session == "store") "Saved file versions" else "Older versions"

/** 397: one store's row with its own thin bar under the name, so the list and the meter tell the same story. */
@Composable private fun CheckpointRow(checkpoint: NativeCheckpoint, share: Float, context: Context) {
    Column(Modifier.fillMaxWidth()) {
        SettingsValueRow(label = uiText(checkpointLabelKey(checkpoint.session)), icon = Icons.Rounded.Restore,
            value = uiText("Files: {0} · {1}").replace("{1}", Formatter.formatShortFileSize(context, checkpoint.bytes)).replace("{0}", "${checkpoint.files}"),
            testTag = "server-checkpoint-${checkpoint.session}")
        if (share > 0f) Box(Modifier.fillMaxWidth().padding(start = SettingsKit.DividerStart, end = 16.dp, bottom = 12.dp).height(3.dp)
            .clip(RoundedCornerShape(BeaconCorners.Hair)).background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
            Box(Modifier.fillMaxWidth(share).fillMaxHeight().background(MaterialTheme.colorScheme.primary.copy(alpha = .8f)))
        }
    }
}
