package dev.hermes.android.updates

import dev.hermes.android.data.ApiFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import org.json.JSONObject

/** Which process still runs old plugin code: the Hermes gateway (a gateway restart fixes it) or only the dashboard (it does not). */
internal enum class RestartKind { None, Gateway, Dashboard }

/**
 * What Hermes reports: [running] is the dashboard's import-time version, [installed] the files on disk, and [gateway] the version the
 * gateway process loaded ("" when Hermes or the plugin is too old to say).
 */
internal data class PluginVersions(val running: String, val installed: String, val gateway: String = "",
    /** 303: this Hermes can restart at its own next free moment, and whether it is waiting for that moment now. */
    val canWait: Boolean = false, val waiting: Boolean = false,
    /** 509: the profile whose gateway the plugin's restart route restarts and can tell is back; "" for an older plugin. */
    val restartProfile: String = "") {
    /** [restartDone]: a gateway restart already finished, so a gateway that cannot be read is not what is still old. */
    fun restartKind(restartDone: Boolean = false): RestartKind = when {
        running.isBlank() || installed.isBlank() -> RestartKind.None
        gateway.isNotBlank() -> when {
            gateway != installed -> RestartKind.Gateway
            running != installed -> RestartKind.Dashboard
            else -> RestartKind.None
        }
        running == installed -> RestartKind.None
        restartDone -> RestartKind.Dashboard
        else -> RestartKind.Gateway
    }
}

internal enum class PluginStatus {
    Hidden, Checking, UpToDate, Available, Updating, Updated, Restart, Busy, Failed,
    /** Hermes refused the restart because it is working; the phone retries when it is idle. */
    Waiting,
    /** The gateway restarted but the dashboard still runs the old plugin: only the owner can restart that. */
    DashboardRestart,
    /** The Hermes gateway restart did not start or did not finish; the next try asks again. */
    RestartFailed,
    /** The plugin is updated and the gateway restarted, but the dashboard restart did not finish: the app can ask for that one restart again. */
    DashboardFailed,
    /** The plugin on Hermes is newer than anything this app can match. */
    Newer,
}

/** 304: the Go back install as the plugin row reports it: [Idle] until the owner taps, then [Installing], then [Done] or [Failed]. */
internal enum class GoBackStage { Idle, Installing, Done, Failed }

/**
 * 304: one tap on Go back, as the row carries it. [failure] is the short sentence for a failure Hermes never put in words (it never
 * answered), and [reason] is Hermes' own answer, shown exactly as it came.
 */
internal data class GoBackUi(val stage: GoBackStage = GoBackStage.Idle, val failure: PluginInstallFailure? = null, val reason: String = "")

/** The "Beacon plugin" row of the update screen. [target] is the plugin version the latest release ships with. */
internal data class PluginRow(val status: PluginStatus = PluginStatus.Hidden, val installed: String = "", val target: String = "",
    /** [PluginStatus.Waiting] because Hermes runs a scheduled job (the plugin answered cron_running): the owner may force past it with Update now. */
    val scheduledJob: Boolean = false,
    /** 304: the stable release older than [installed] that Go back restores, from the signed channel; null offers no Go back. */
    val previous: PublishedCommit? = null,
    /** 304: the Go back install in flight, or as it ended. */
    val back: GoBackUi = GoBackUi(),
    /** 303: Hermes was working when read and can wait, so "When Hermes is free" is offered beside the update. */
    val offerWhenFree: Boolean = false,
    /** 303: [PluginStatus.Waiting] because Hermes waits for a free moment; Update now stops waiting. */
    val whenFree: Boolean = false) {
    /** The sentence behind the row's state, shown beside the version. */
    val text: String get() = when (status) {
        PluginStatus.Checking -> "Checking…"
        PluginStatus.UpToDate -> "Up to date"
        PluginStatus.Available -> "Update available"
        PluginStatus.Updating -> "Updating…"
        PluginStatus.Updated -> "Updated"
        PluginStatus.Restart -> "Restart Hermes"
        PluginStatus.Busy -> "Hermes is busy. Try again later."
        PluginStatus.Failed -> "Beacon on Hermes didn't update"
        PluginStatus.Waiting -> if (whenFree) StepNote.WhenFree else if (scheduledJob) StepNote.ScheduledJob else "Hermes is busy. It restarts when idle."
        PluginStatus.DashboardRestart -> StepNote.DashboardManual
        PluginStatus.RestartFailed -> StepNote.GatewayFailed
        PluginStatus.DashboardFailed -> "Beacon is updated. The Hermes dashboard didn't restart."
        PluginStatus.Newer -> "Beacon on Hermes is newer than this app. Update the app."
        PluginStatus.Hidden -> ""
    }
    /** A tap on Update (or Restart Hermes, or Restart dashboard) can move this forward. */
    val actionable: Boolean get() = status in setOf(PluginStatus.Available, PluginStatus.Busy, PluginStatus.Failed,
        PluginStatus.Restart, PluginStatus.Waiting, PluginStatus.RestartFailed, PluginStatus.DashboardFailed)
    /** The row needs the owner's attention, even when nothing on the phone can fix it (the dashboard restart, a plugin newer than the app). */
    val attention: Boolean get() = actionable || status == PluginStatus.DashboardRestart || status == PluginStatus.Newer
    /** A Hermes restart is what is pending (the hub says "Restart Hermes" for this, and "Update Hermes plugin" for the rest of [actionable]). */
    val restartPending: Boolean get() = status in setOf(PluginStatus.Restart, PluginStatus.Waiting, PluginStatus.RestartFailed, PluginStatus.DashboardRestart, PluginStatus.DashboardFailed)
    /** 304: Go back is offered only for a stable release older than the plugin Hermes runs now. */
    val canGoBack: Boolean get() = previous != null && olderVersion(previous.version, installed)
}

/** 304: the row at the tap: the release it restores, and that Hermes is installing it. No confirm comes before it. */
internal fun PluginRow.goingBack(previous: PublishedCommit): PluginRow = copy(previous = previous, back = GoBackUi(GoBackStage.Installing))

/** 304: the row the manager shows; the signed previous release comes from the check for the installed plugin. */
internal fun pluginRowWithGoBack(stored: PluginRow?, built: PluginRow, cached: Pair<String, PublishedCommit?>?): PluginRow {
    if (stored == null) return built.copy(previous = cached?.takeIf { it.first == built.installed }?.second)
    if (stored.back.stage != GoBackStage.Idle) return stored
    return if (cached != null && cached.first == stored.installed) stored.copy(previous = cached.second) else stored
}

/** Every status text the plugin row shows through uiText, the labels, notes and spoken states of the update steps, and the hero's action labels. */
internal val PluginRowStrings = (PluginStatus.entries.map { PluginRow(it).text } + UpdateStepStrings + StepNote.all + StepStateText.all + HeroActionStrings)
    .filter(String::isNotBlank).distinct()

/** The version route answered with no version at all: a 1.2.2 plugin on a Hermes without PyYAML. It is installed, but old. */
internal class BlankPluginVersion : Exception("the plugin reports no version")

/** What the phone learned about the plugin on Hermes. */
internal sealed interface PluginProbe {
    /** No Hermes session, no plugin, or not the owner: nothing to update. */
    data object None : PluginProbe
    data object Checking : PluginProbe
    /** An older plugin without the version route: installed, but old. */
    data object Unreadable : PluginProbe
    data object Failed : PluginProbe
    data class Read(val versions: PluginVersions, val busy: Boolean = false) : PluginProbe
}

internal fun pluginStatusFor(versions: PluginVersions, target: String, restartDone: Boolean = false): PluginStatus {
    // One release is one version of the app and the plugin: a plugin past the release has no app that matches it.
    if (olderVersion(target, versions.installed)) return PluginStatus.Newer
    if (olderVersion(versions.installed, target)) return PluginStatus.Available
    val behind = olderVersion(versions.running, target) || versions.gateway.isNotBlank() && olderVersion(versions.gateway, target)
    if (!behind) return PluginStatus.UpToDate
    return when (versions.restartKind(restartDone)) {
        RestartKind.Dashboard -> PluginStatus.DashboardRestart
        RestartKind.Gateway -> PluginStatus.Restart
        RestartKind.None -> PluginStatus.UpToDate
    }
}

/**
 * Owner, 3 Nov: the app and the plugin are one version. The app goes on only when the plugin runs the release's version (or is past it),
 * or when this Hermes has no plugin to match ([PluginStatus.Hidden]); a plugin that did not update or still waits for a restart holds it back.
 */
internal fun pluginAllowsApp(row: PluginRow): Boolean =
    row.status in setOf(PluginStatus.Hidden, PluginStatus.UpToDate, PluginStatus.Updated, PluginStatus.Newer)

/**
 * A dashboard that is still old after a restart of its own failed is not one that cannot restart itself: the phone offers that restart again
 * ([PluginStatus.DashboardFailed]) instead of sending the owner to the computer. [failed] is the phone's memory of that failure.
 */
internal fun PluginRow.afterDashboardFailure(failed: Boolean): PluginRow =
    if (failed && status == PluginStatus.DashboardRestart) copy(status = PluginStatus.DashboardFailed) else this

/** A failed check hides the row: there is nothing to say about a plugin the phone could not reach. */
internal fun pluginRowFor(probe: PluginProbe, target: String, memo: RestartMemo = RestartMemo()): PluginRow = when {
    target.isBlank() -> PluginRow()
    probe is PluginProbe.Checking -> PluginRow(PluginStatus.Checking, "", target)
    probe is PluginProbe.Unreadable -> PluginRow(PluginStatus.Available, "", target)
    probe is PluginProbe.Read -> pluginStatusFor(probe.versions, target, memo.completed).let { status ->
        // 303: the wait is read from Hermes, never remembered, so the line goes by itself once Hermes has restarted.
        val waiting = status == PluginStatus.Restart && probe.versions.waiting
        PluginRow(if (waiting) PluginStatus.Waiting else status, probe.versions.installed, target, whenFree = waiting, offerWhenFree = probe.busy)
    }
    else -> PluginRow()
}

/**
 * The gateway restart this phone asked Hermes for: its [pid] and when ([at], phone clock), kept beside the pending flag so a tap polls
 * a restart still in flight instead of starting a second one. [completed] says that restart finished.
 */
internal data class RestartMemo(val pid: Int = 0, val at: Long = 0, val completed: Boolean = false) {
    fun encode(): String = if (this == RestartMemo()) "" else JSONObject().put("pid", pid).put("at", at).put("done", completed).toString()
    /** A restart this recent may still be running; an older pid is only history. */
    fun inFlight(now: Long): Boolean = pid > 0 && !completed && now >= at && now - at <= RESTART_MEMORY_MS
    companion object {
        const val RESTART_MEMORY_MS = 10 * 60_000L
        fun decode(value: String?): RestartMemo = runCatching {
            val json = JSONObject(value.orEmpty())
            RestartMemo(json.optInt("pid"), json.optLong("at"), json.optBoolean("done"))
        }.getOrDefault(RestartMemo())
    }
}

/**
 * How a restart request ended. [Pending]: not confirmed yet, the next try polls it. [Waiting]: Hermes is working. [Call]: a call is running.
 * [CronRunning]: Hermes runs a scheduled job a restart would cut; it waits for the job unless the owner forces it.
 * [WhenFree]: Hermes took the restart for its own next free moment. [Unavailable]: the plugin's route did not answer and started nothing.
 * [Updating]: Hermes is updating itself, so nothing was started.
 */
internal enum class RestartResult { Completed, Pending, Waiting, Call, Failed, CronRunning, WhenFree, Unavailable, Updating }

/**
 * How a dashboard restart ended. [Unsupported]: this plugin has no such route (it predates it, or runs on a machine that cannot do it),
 * so only the owner can restart the dashboard.
 */
internal enum class DashboardRestartResult { Completed, Waiting, Call, Failed, Unsupported }

internal interface PluginEndpoint {
    suspend fun version(): PluginVersions
    suspend fun update(): JSONObject
    /**
     * Restarts the Hermes gateway the safe way (never an interrupt). [last] is the restart already asked for; [remember] is told each pid
     * before it is waited on, and when it finishes. No forced restart fallback.
     */
    suspend fun restart(last: RestartMemo = RestartMemo(), remember: (RestartMemo) -> Unit = {}): RestartResult = RestartResult.Failed
    /** The same restart, past a running scheduled job: the owner tapped Update now. */
    suspend fun restartPastScheduledJob(last: RestartMemo = RestartMemo(), remember: (RestartMemo) -> Unit = {}): RestartResult = restart(last, remember)
    /** 303: asks Hermes to restart by itself at its next free moment; a second ask while it waits is ignored by Hermes. */
    suspend fun restartWhenFree(): RestartResult = RestartResult.Failed
    /**
     * Restarts the Hermes dashboard through the plugin's own helper and waits until the new dashboard answers. [onReconnecting] is told
     * true while the dashboard is down and false when it answers again.
     */
    suspend fun restartDashboard(onReconnecting: (Boolean) -> Unit = {}): DashboardRestartResult = DashboardRestartResult.Unsupported
}

private suspend fun restartUpdatedPlugin(endpoint: PluginEndpoint, installed: String, target: String, memo: RestartMemo, remember: (RestartMemo) -> Unit, steps: StepTracker, pause: suspend (Long) -> Unit, force: Boolean = false, free: Boolean = false): PluginRow {
    fun row(status: PluginStatus, from: String = installed) = PluginRow(status, from, target)
    steps.active(UpdateStep.PluginGateway)
    return try {
        when (if (force) endpoint.restartPastScheduledJob(memo, remember) else if (free) endpoint.restartWhenFree() else endpoint.restart(memo, remember)) {
            RestartResult.WhenFree -> { steps.clear(); row(PluginStatus.Waiting).copy(whenFree = true) }
            RestartResult.Waiting -> { steps.hold(UpdateStep.PluginGateway, StepNote.Busy); row(PluginStatus.Waiting) }
            RestartResult.CronRunning -> { steps.hold(UpdateStep.PluginGateway, StepNote.ScheduledJob); row(PluginStatus.Waiting).copy(scheduledJob = true) }
            RestartResult.Call -> { steps.fail(UpdateStep.PluginGateway, StepNote.Call); row(PluginStatus.Busy) }
            RestartResult.Updating -> { steps.fail(UpdateStep.PluginGateway, StepNote.HermesBusy); row(PluginStatus.Busy) }
            RestartResult.Pending -> { steps.fail(UpdateStep.PluginGateway, StepNote.GatewayFailed); row(PluginStatus.Restart) }
            RestartResult.Failed, RestartResult.Unavailable -> { steps.fail(UpdateStep.PluginGateway, StepNote.GatewayFailed); row(PluginStatus.RestartFailed) }
            RestartResult.Completed -> {
                steps.done(UpdateStep.PluginGateway)
                val current = endpoint.version()
                when {
                    olderVersion(current.installed, target) -> { steps.fail(UpdateStep.PluginInstall, StepNote.PluginFailed); row(PluginStatus.Available, current.installed) }
                    // A restart that finished leaves a stale dashboard (or gateway) behind: the dashboard is restarted next, a stale gateway is said so.
                    current.restartKind(restartDone = true) == RestartKind.Dashboard -> restartDashboardStep(endpoint, current.installed, target, steps, pause)
                    current.restartKind(restartDone = true) == RestartKind.Gateway -> { steps.fail(UpdateStep.PluginGateway, StepNote.GatewayFailed); row(PluginStatus.Restart, current.installed) }
                    else -> { steps.skip(UpdateStep.PluginDashboard); steps.complete(); row(PluginStatus.Updated, current.installed) }
                }
            }
        }
    } catch (error: CancellationException) { throw error }
    catch (_: Exception) { steps.fail(steps.rows.active?.step ?: UpdateStep.PluginGateway, StepNote.GatewayFailed); row(PluginStatus.Restart) }
}

/**
 * Restarts the dashboard so it loads the new plugin, then reads what the new dashboard imported: that, not the helper's word, is what
 * says it worked. A Hermes plugin without the route leaves the restart to the owner, as it always did.
 */
private suspend fun restartDashboardStep(endpoint: PluginEndpoint, installed: String, target: String, steps: StepTracker, pause: suspend (Long) -> Unit): PluginRow {
    fun row(status: PluginStatus, from: String = installed) = PluginRow(status, from, target)
    steps.active(UpdateStep.PluginDashboard)
    val result = try { endpoint.restartDashboard { reconnecting -> steps.note(UpdateStep.PluginDashboard, if (reconnecting) StepNote.Reconnecting else "") } }
    catch (error: CancellationException) { throw error }
    catch (_: Exception) { DashboardRestartResult.Failed }
    return when (result) {
        // A dashboard too old for the route is restarted by the gateway, which started with the new plugin: wait for that restart.
        DashboardRestartResult.Unsupported -> awaitGatewayLedRestart(endpoint, target, steps, pause)?.let { now ->
            steps.done(UpdateStep.PluginDashboard); steps.complete(); row(PluginStatus.Updated, now.installed)
        } ?: run { steps.fail(UpdateStep.PluginDashboard, StepNote.DashboardManual); row(PluginStatus.DashboardRestart) }
        // A dashboard on a plugin from before 1.1.27 still refuses while Hermes is busy; the gateway, just restarted with the new plugin,
        // restarts it whatever Hermes is doing (owner, 3 Nov), so the phone waits for that instead of waiting for Hermes to be idle.
        DashboardRestartResult.Waiting -> awaitGatewayLedRestart(endpoint, target, steps, pause)?.let { now ->
            steps.done(UpdateStep.PluginDashboard); steps.complete(); row(PluginStatus.Updated, now.installed)
        } ?: run { steps.hold(UpdateStep.PluginDashboard, StepNote.Busy); row(PluginStatus.Waiting) }
        DashboardRestartResult.Call -> { steps.fail(UpdateStep.PluginDashboard, StepNote.Call); row(PluginStatus.Busy) }
        DashboardRestartResult.Failed -> { steps.fail(UpdateStep.PluginDashboard, StepNote.DashboardFailed); row(PluginStatus.DashboardFailed) }
        DashboardRestartResult.Completed -> {
            var now: PluginVersions? = null
            for (attempt in 0 until 5) {
                if (attempt > 0) pause(1000)
                now = try { endpoint.version() } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
                if (now != null) break
            }
            if (now != null && now.restartKind(restartDone = true) == RestartKind.None && !olderVersion(now.installed, target)) {
                steps.done(UpdateStep.PluginDashboard); steps.complete(); row(PluginStatus.Updated, now.installed)
            } else { steps.fail(UpdateStep.PluginDashboard, StepNote.DashboardFailed); row(PluginStatus.DashboardFailed) }
        }
    }
}

/** How long the phone waits for the gateway to restart a dashboard that is too old to restart itself. */
internal const val GATEWAY_LED_RESTART_MS = 150_000L

/** How many one-second looks at the plugin's version follow an install whose reply was lost: the install may still be running on Hermes. */
private const val LOST_REPLY_POLLS = 90

/** The versions once the dashboard runs the new plugin, or null when it did not within [GATEWAY_LED_RESTART_MS]. */
private suspend fun awaitGatewayLedRestart(endpoint: PluginEndpoint, target: String, steps: StepTracker, pause: suspend (Long) -> Unit): PluginVersions? {
    var waited = 0L
    while (true) {
        val now = try { endpoint.version() } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
        steps.note(UpdateStep.PluginDashboard, if (now == null) StepNote.Reconnecting else "")
        if (now != null && now.restartKind(restartDone = true) == RestartKind.None && !olderVersion(now.installed, target)) return now
        if (waited >= GATEWAY_LED_RESTART_MS) return null
        pause(2000); waited += 2000
    }
}

/** Reads the plugin version; a 404 on the version route is an older plugin, a 403 means this account is not the owner. */
internal suspend fun probePlugin(endpoint: PluginEndpoint): PluginProbe = try {
    PluginProbe.Read(endpoint.version())
} catch (error: CancellationException) { throw error }
catch (error: Exception) {
    when {
        error is ApiFailure && error.status == 403 -> PluginProbe.None
        error is ApiFailure && error.status == 404 || error is BlankPluginVersion -> PluginProbe.Unreadable
        else -> PluginProbe.Failed
    }
}

/**
 * Runs Hermes' own pinned install once and says how the plugin row ends. It never throws (so the app update that follows
 * is never blocked). [memo] and [remember] carry the restart already asked for.
 * [steps] is told each step as it really starts and ends; a step this update does not need is skipped, never shown as done.
 */
internal suspend fun runPluginUpdate(
    endpoint: PluginEndpoint, target: String, restartOnly: Boolean = false,
    memo: RestartMemo = RestartMemo(), remember: (RestartMemo) -> Unit = {}, steps: StepTracker = StepTracker(), forceRestart: Boolean = false, whenFree: Boolean = false,
    pause: suspend (Long) -> Unit = { delay(it) },
): PluginRow {
    var before: PluginVersions? = null
    // A plugin that cannot read its own version still installs; the new one is read after the dashboard restarts.
    var blank = false
    suspend fun read(): PluginVersions? = try { endpoint.version() } catch (error: CancellationException) { throw error }
        catch (error: BlankPluginVersion) { blank = true; null } catch (_: Exception) { null }
    try {
        before = runCatching { endpoint.version() }.getOrNull()
        val current = before
        // 303: a Hermes already waiting for a free moment stays waiting through every other run (a retry, a notice tap); only Update now forces.
        val free = !forceRestart && (whenFree || current?.waiting == true)
        val kind = current?.restartKind(memo.completed) ?: RestartKind.None
        // Only the dashboard is old: a gateway restart changes nothing, so none is asked for.
        if (kind == RestartKind.Dashboard) {
            steps.plan(UpdateStep.PluginDashboard)
            return restartDashboardStep(endpoint, current?.installed.orEmpty(), target, steps, pause)
        }
        if (kind == RestartKind.Gateway || restartOnly && current != null && !olderVersion(current.installed, target)) {
            // A gateway that says it already runs the installed version needs no restart even when an earlier one was left pending.
            if (kind == RestartKind.None && current?.gateway?.isNotBlank() == true) { steps.clear(); return PluginRow(PluginStatus.Updated, current.installed, target) }
            steps.plan(UpdateStep.PluginGateway, UpdateStep.PluginDashboard)
            return restartUpdatedPlugin(endpoint, current?.installed.orEmpty(), target, memo, remember, steps, pause, forceRestart, free)
        }
        steps.plan(UpdateStep.PluginDownload, UpdateStep.PluginInstall, UpdateStep.PluginGateway, UpdateStep.PluginDashboard)
        // Hermes downloads the new plugin and puts it in place in this one request: it is the download until it answers.
        steps.active(UpdateStep.PluginDownload)
        // A reply lost after the request left (a slow install outlasting the phone's read time) may still have installed the plugin: go on to
        // the versions below instead of failing the step, which would also stop the app update. [response] is null then.
        val response = try { endpoint.update() } catch (error: CancellationException) { throw error } catch (error: Exception) { if (lostReply(error)) null else throw error }
        if (response != null && !response.optBoolean("ok")) { steps.fail(UpdateStep.PluginDownload, StepNote.PluginFailed); return PluginRow(PluginStatus.Failed, before?.installed.orEmpty(), target) }
        // New files are on disk: whatever restart was remembered belonged to the version before.
        remember(RestartMemo())
        val unchanged = response?.optBoolean("unchanged") == true
        if (unchanged) steps.skipAll(UpdateStep.PluginDownload, UpdateStep.PluginInstall)
        else { steps.done(UpdateStep.PluginDownload); steps.active(UpdateStep.PluginInstall) }
        var latest = read()
        if (!unchanged) {
            // Hermes reports the new version a moment after the update call returns; after a lost reply the install may still be running.
            for (attempt in 0 until if (response == null) LOST_REPLY_POLLS else 10) {
                if (latest != null && latest != before || blank) break
                pause(1000)
                latest = read() ?: latest
            }
        }
        if (latest == null && blank && response?.optBoolean("ok") == true) { steps.done(UpdateStep.PluginInstall); steps.skip(UpdateStep.PluginGateway); return restartDashboardStep(endpoint, "", target, steps, pause) }
        val done = latest ?: run { steps.fail(UpdateStep.PluginInstall, StepNote.PluginFailed); return PluginRow(PluginStatus.Failed, before?.installed.orEmpty(), target) }
        if (!olderVersion(done.installed, target)) steps.done(UpdateStep.PluginInstall)
        if (response?.optBoolean("restart_required") == true || done.restartKind() == RestartKind.Gateway)
            return restartUpdatedPlugin(endpoint, done.installed, target, RestartMemo(), remember, steps, pause, forceRestart, free)
        steps.skip(UpdateStep.PluginGateway)
        if (olderVersion(done.installed, target)) { steps.fail(UpdateStep.PluginInstall, StepNote.PluginFailed); return PluginRow(PluginStatus.Failed, done.installed, target) }
        if (done.restartKind() == RestartKind.Dashboard) return restartDashboardStep(endpoint, done.installed, target, steps, pause)
        steps.skip(UpdateStep.PluginDashboard); steps.complete()
        return PluginRow(PluginStatus.Updated, done.installed, target)
    } catch (error: CancellationException) { throw error }
    catch (error: Exception) {
        val installed = before?.installed.orEmpty()
        return when {
            error is ApiFailure && (error.status == 403 || error.status == 404) -> { steps.clear(); PluginRow() }
            error is ApiFailure && error.status in setOf(409, 423, 429) -> { steps.rows.active?.let { steps.fail(it.step, StepNote.HermesBusy) }; PluginRow(PluginStatus.Busy, installed, target) }
            // Hermes' scan said no, and forcing never overrides it: the step says that instead of "Didn't update".
            else -> { steps.rows.active?.let { steps.fail(it.step, if (scanBlocked(error)) StepNote.PluginBlocked else StepNote.PluginFailed) }; PluginRow(PluginStatus.Failed, installed, target) }
        }
    }
}

/**
 * 304: Hermes' own install pinned to [previous]'s signed commit — the route the forward update posts — with the row as it really ends.
 * The owner's tap is the decision, so nothing is confirmed first: Hermes' own answer is what the row says, its reason for a refusal
 * included. It never throws (the screen's other work carries on), and [row]'s target stays the newest release, so a plugin restored to
 * an older one is offered again as the update it is.
 */
internal suspend fun runPluginGoBack(endpoint: PluginEndpoint, previous: PublishedCommit, row: PluginRow, memo: RestartMemo = RestartMemo()): PluginRow {
    fun answered(versions: PluginVersions?, back: GoBackUi) =
        (versions?.let { pluginRowFor(PluginProbe.Read(it), row.target, memo) } ?: row).copy(previous = previous, back = back)
    suspend fun read(): PluginVersions? = try { endpoint.version() } catch (error: CancellationException) { throw error } catch (_: Exception) { null }
    val before = read()
    // Nothing is offered to go back to until that version is looked up, and the row says why the tap did nothing.
    if (before != null && before.installed != row.installed) return pluginRowFor(PluginProbe.Read(before), row.target, memo).copy(back = GoBackUi(GoBackStage.Failed))
    return try {
        val response = endpoint.update()
        // A refusal Hermes put in words is that reason, not a sentence this app made up.
        if (!response.optBoolean("ok")) answered(before, GoBackUi(GoBackStage.Failed, PluginInstallFailure.Error, response.optString("error").trim()))
        else answered(read() ?: PluginVersions(previous.version, previous.version), GoBackUi(GoBackStage.Done))
    } catch (error: CancellationException) { throw error }
    catch (error: Exception) { answered(before, GoBackUi(GoBackStage.Failed, installFailure(error), hermesReason(error))) }
}

/** 304: Hermes' own words for a refusal ("Security scan blocked plugin install: …"), or "" for a failure that never reached it. */
internal fun hermesReason(error: Exception): String = (error as? ApiFailure)?.message?.trim().orEmpty()
