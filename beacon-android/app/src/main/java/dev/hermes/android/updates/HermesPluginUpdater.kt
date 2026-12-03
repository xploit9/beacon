package dev.hermes.android.updates

import dev.hermes.android.BuildConfig
import dev.hermes.android.core.PLUGIN_VERSION_PATTERN
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeAuthExpiredException
import org.json.JSONObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [commitFor] names the commit of the release being installed (the update's own release, so a newer one published meanwhile is not taken);
 * the update is Hermes' installer pinned to it, never `git pull`, so every install runs exactly the published release.
 */
internal class HermesPluginUpdater(
    private val client: BeaconClient,
    private val commitFor: suspend () -> String = { GitHubReleases(userAgent = "Beacon-Android/${BuildConfig.VERSION_NAME}").latestCommit().commit },
    private val clock: () -> Long = System::currentTimeMillis,
) : PluginEndpoint {
    /** How restart polling waits between asks; tests shorten it. */
    internal var pause: suspend (Long) -> Unit = { delay(it) }

    override suspend fun version(): PluginVersions {
        val response = client.nativeRequest("/api/plugins/beacon/mobile/plugin/version")
        // "gateway" is the version the Hermes gateway loaded; a plugin that predates it sends nothing, and "" means Hermes does not know.
        val gateway = (response.opt("gateway") as? String).orEmpty().trim().takeIf { PLUGIN_VERSION_PATTERN.matches(it) }.orEmpty()
        val versions = PluginVersions(response.getString("running"), response.getString("installed"), gateway)
        if (versions.running.isBlank() && versions.installed.isBlank()) throw BlankPluginVersion()
        require(versions.running.isNotBlank() && versions.installed.isNotBlank())
        return versions
    }

    // A tree Hermes will not take even when forced (a dangerous scan verdict) comes back as HTTP 400, which the caller reads as a failed update.
    override suspend fun update(): JSONObject = client.nativeRequest("/api/dashboard/agent-plugins/install", "POST", pluginInstallBody(commitFor()))

    /**
     * Waits for the restart [pid] to finish and the gateway to serve again. Where the dashboard runs inside the gateway, its routes are down for
     * the whole restart (57-113 s live, migrate-129), so the wait outlasts the plugin's own verdict instead of calling a slow restart failed.
     */
    private suspend fun awaitRestart(pid: Int): RestartResult = withTimeoutOrNull(RESTART_WAIT_MS + 30_000) {
        val start = clock()
        while (clock() - start < RESTART_WAIT_MS) {
            pause(1000)
            val status = try { client.nativeRequest("/api/plugins/beacon/admin/plugin/restart/status", params = mapOf("pid" to pid.toString())) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { continue }
            if (status.optInt("pid") != pid || status.optBoolean("failed")) return@withTimeoutOrNull RestartResult.Failed
            if (status.opt("completed") == true && HermesPluginInstaller(client).gateway().running) return@withTimeoutOrNull RestartResult.Completed
        }
        RestartResult.Pending
    } ?: RestartResult.Pending

    override suspend fun restart(last: RestartMemo, remember: (RestartMemo) -> Unit): RestartResult = restartWith(last, remember, force = false)

    /** Update now: the same restart, past a scheduled job Hermes is running (the plugin's force). */
    override suspend fun restartPastScheduledJob(last: RestartMemo, remember: (RestartMemo) -> Unit): RestartResult = restartWith(last, remember, force = true)

    private suspend fun restartWith(last: RestartMemo, remember: (RestartMemo) -> Unit, force: Boolean): RestartResult = try {
        run {
            // A restart this phone already asked for is polled first: asking again while it runs would start a second one.
            if (last.inFlight(clock())) {
                when (awaitRestart(last.pid)) {
                    RestartResult.Completed -> { remember(last.copy(completed = true)); return@run RestartResult.Completed }
                    RestartResult.Pending -> return@run RestartResult.Pending
                    else -> remember(RestartMemo())
                }
            }
            val response = try { client.nativeRequest("/api/plugins/beacon/admin/plugin/restart", "POST", JSONObject().apply { if (force) put("force", true) }) }
            // Hermes refuses a restart during an owner call with 409.
            catch (error: ApiFailure) { return@run if (error.status == 409) RestartResult.Call else RestartResult.Failed }
            val pid = response.optInt("restart_pid")
            if (response.opt("restart_started") != true || pid <= 0) {
                return@run when (response.optString("restart_error_code")) {
                    // A plugin from before 1.1.27 still refuses while Hermes is busy. Owner, 3 Nov: an update asked for from the phone restarts
                    // Hermes whatever it is doing, so Hermes' own forced restart (the one its dashboard's Restart uses) goes ahead instead.
                    "live_sessions" -> forcedRestart(remember)
                    "owner_call" -> RestartResult.Call
                    // Hermes runs a scheduled job a restart would cut: wait for it, unless the owner forces it (Update now).
                    "cron_running" -> RestartResult.CronRunning
                    // The same pid as the restart before: that one is not new, so wait on it instead of reporting a failure.
                    "stale" -> if (pid > 0 || last.pid > 0) pendingOn(pid.takeIf { it > 0 } ?: last.pid, last, remember) else RestartResult.Pending
                    else -> RestartResult.Failed
                }
            }
            val memo = RestartMemo(pid, clock())
            remember(memo)
            pendingOn(pid, memo, remember, alreadyKnown = true)
        }
    } catch (error: CancellationException) { throw error }
    catch (_: Exception) { RestartResult.Failed }

    /** Hermes' `POST /api/gateway/restart`: `gateway restart --interrupt`, which live sessions never refuse; polled like any other restart. */
    private suspend fun forcedRestart(remember: (RestartMemo) -> Unit): RestartResult {
        val response = client.nativeRequest(GATEWAY_RESTART, "POST", JSONObject())
        val pid = response.optInt("pid")
        if (response.opt("ok") != true || pid <= 0) return RestartResult.Failed
        val memo = RestartMemo(pid, clock())
        remember(memo)
        return pendingOn(pid, memo, remember, alreadyKnown = true)
    }

    private suspend fun pendingOn(pid: Int, memo: RestartMemo, remember: (RestartMemo) -> Unit, alreadyKnown: Boolean = false): RestartResult {
        val known = if (alreadyKnown) memo else RestartMemo(pid, if (memo.pid == pid) memo.at else clock()).also(remember)
        return when (val result = awaitRestart(pid)) {
            RestartResult.Completed -> result.also { remember(known.copy(completed = true)) }
            RestartResult.Failed -> result.also { remember(RestartMemo()) }
            else -> result
        }
    }

    /**
     * The plugin's own helper restarts the dashboard and records each step in a file the new dashboard reads, so the phone asks
     * the same route before, during and after. A plugin without the route answers 404 and leaves the restart to the owner.
     */
    override suspend fun restartDashboard(onReconnecting: (Boolean) -> Unit): DashboardRestartResult {
        try {
            val response = try { client.nativeRequest(DASHBOARD_RESTART, "POST", JSONObject()) }
            catch (error: ApiFailure) {
                return when (error.status) { 404, 405 -> DashboardRestartResult.Unsupported; 409 -> DashboardRestartResult.Call; else -> DashboardRestartResult.Failed }
            }
            val code = response.optString("restart_error_code")
            val id = response.optString("restart_id")
            return when {
                code == "live_sessions" -> DashboardRestartResult.Waiting
                code == "unsupported" -> DashboardRestartResult.Unsupported
                // A restart this phone (or another) already started is joined, not started twice.
                id.isNotBlank() && (response.optBoolean("restart_started") || code == "in_progress") -> awaitDashboard(id, onReconnecting)
                else -> DashboardRestartResult.Failed
            }
        } catch (error: CancellationException) { throw error }
        catch (_: Exception) { return DashboardRestartResult.Failed }
    }

    /** Asks for the restart's steps once a second (the dashboard is down for part of it, and answers again when it is back) until it ends or two and a half minutes pass. */
    private suspend fun awaitDashboard(id: String, onReconnecting: (Boolean) -> Unit): DashboardRestartResult {
        repeat(DASHBOARD_POLLS) {
            pause(1000)
            val status = try { client.nativeRequest(DASHBOARD_STATUS, params = mapOf("id" to id)).also { onReconnecting(false) } }
            catch (error: CancellationException) { throw error }
            catch (_: NativeAuthExpiredException) { return DashboardRestartResult.Failed }
            catch (_: Exception) { onReconnecting(true); return@repeat }
            when (status.optString("state")) {
                "completed" -> return DashboardRestartResult.Completed
                "failed" -> return if (status.optString("reason") == "live_sessions") DashboardRestartResult.Waiting else DashboardRestartResult.Failed
                "unknown" -> return DashboardRestartResult.Failed
            }
        }
        return DashboardRestartResult.Failed
    }

    private companion object {
        const val GATEWAY_RESTART = "/api/gateway/restart"
        const val DASHBOARD_RESTART = "/api/plugins/beacon/admin/dashboard/restart"
        const val DASHBOARD_STATUS = "/api/plugins/beacon/admin/dashboard/restart/status"
        /** Past the plugin's 180 s GATEWAY_RESTART_WINDOW, after which it answers `failed` if the same gateway still serves. */
        const val RESTART_WAIT_MS = 200_000L
        const val DASHBOARD_POLLS = 150
    }
}
