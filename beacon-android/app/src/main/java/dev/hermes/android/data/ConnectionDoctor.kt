package dev.hermes.android.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONObject

/** The three things the owner can be told about: whether Hermes answered, whether it is running, and whether this phone is signed in. */
internal enum class ConnectionDoctorStage(val label: String) { Connection("Connection"), Hermes("Hermes"), SignIn("Sign-in") }

internal enum class ConnectionDoctorStatus(val label: String) { Passed("Passed"), Failed("Failed"), Skipped("Skipped") }

internal enum class ConnectionDoctorFix(val label: String) {
    NetworkSettings("Open network settings"), OpenTailscale("Open Tailscale"),
    RestartTailscale("Restart Tailscale"), Reconnect("Reconnect"), CheckNow("Check now"),
    RestartGateway("Restart Hermes"), SignIn("Sign in"),
}

internal enum class ConnectionGatewayOutcome { Running, Restarting, Stopped, Unknown }

internal data class ConnectionDoctorResult(val stage: ConnectionDoctorStage, val status: ConnectionDoctorStatus, val line: String)

internal data class ConnectionDoctorReport(val results: List<ConnectionDoctorResult>, val fix: ConnectionDoctorFix?)

/** Hermes' answer to the app's own status request, or the error that stopped it; both empty when the request timed out. */
internal data class ConnectionDoctorAnswer(val status: JSONObject? = null, val error: Throwable? = null)

/** What the owner reads when Hermes did not answer, and the one button that helps. */
internal data class ConnectionDoctorFailure(val line: String, val fix: ConnectionDoctorFix)

internal val ConnectionDoctorStages = ConnectionDoctorStage.values().toList()

internal val ConnectionDoctorStrings = listOf(
    "Connection doctor", "Check connection stages", "Checking connection...", "Restarting…",
    "Connection", "Hermes", "Sign-in", "Passed", "Failed", "Skipped",
    "Connected", "Running", "Sign-in is valid", "Sign-in is missing", "Earlier check failed",
    "Hermes is restarting. Try again in a moment.", "Hermes is reconnecting. Try again in a moment.",
    "Hermes isn't answering yet. Try again in a moment.",
    "Hermes isn't running on your computer", "Hermes couldn't do that. Try again.",
    "Tailscale is off", "Your computer may be asleep, or Tailscale is stuck.", "Can't reach Hermes · check your connection",
    "Check that the Hermes computer is on.", "You're offline", "Can't connect securely. Check the address and the server's certificate.",
    "Open network settings", "Open Tailscale", "Restart Tailscale", "Reconnect", "Check now", "Restart Hermes", "Sign in",
)

/** The active default network only: a VPN on another network is not evidence for the connection this phone is using. */
internal fun activeNetworkIsVpn(context: Context): Boolean {
    val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
    return runCatching { manager.getNetworkCapabilities(manager.activeNetwork) }.getOrNull()?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
}

/** Draining is healthy (Hermes counts running plus draining as alive, and a restart interrupts replies a drain waits for); only
 * a really stopped gateway may restart, starting or stopping is told to wait, and an unreadable state stays Reconnect. */
internal fun connectionGatewayOutcome(status: JSONObject): ConnectionGatewayOutcome {
    val hasRunning = status.has("gateway_running") && !status.isNull("gateway_running")
    val running = status.opt("gateway_running")
    if (hasRunning && running !is Boolean) return ConnectionGatewayOutcome.Unknown
    if (running == false) return ConnectionGatewayOutcome.Stopped
    val hasState = status.has("gateway_state") && !status.isNull("gateway_state")
    val rawState = status.opt("gateway_state")
    if (hasState && rawState !is String) return ConnectionGatewayOutcome.Unknown
    val state = (rawState as? String).orEmpty().trim().lowercase()
    return when (state) {
        "running", "degraded", "draining" -> ConnectionGatewayOutcome.Running
        "starting", "stopping" -> ConnectionGatewayOutcome.Restarting
        "stopped", "failed", "startup_failed" -> ConnectionGatewayOutcome.Stopped
        "" -> if (running == true) ConnectionGatewayOutcome.Running else ConnectionGatewayOutcome.Unknown
        else -> ConnectionGatewayOutcome.Unknown
    }
}

internal fun connectionSignInValid(auth: AuthContext, origin: String, authenticatedOwner: String, now: Long = System.currentTimeMillis()): Boolean =
    authenticatedOwner.isNotBlank() && auth.origin == origin && auth.owner == authenticatedOwner &&
    auth.cachedScopeFor(origin, replacingAccount = false, now) != null

/** Asks Hermes first and explains after: one request through the app's own client proves the phone's internet, Tailscale, the
 * address and the dashboard at once. Only a request that failed is classified, in [classify], against the phone's network. */
internal suspend fun runConnectionDoctor(
    ask: suspend () -> ConnectionDoctorAnswer,
    classify: suspend (Throwable?) -> ConnectionDoctorFailure,
    signIn: suspend () -> Boolean,
    connected: () -> Boolean,
    canRestart: Boolean = true,
): ConnectionDoctorReport {
    val results = mutableListOf<ConnectionDoctorResult>()
    fun pass(stage: ConnectionDoctorStage, line: String) { results += ConnectionDoctorResult(stage, ConnectionDoctorStatus.Passed, line) }
    fun report(failed: ConnectionDoctorStage, line: String, fix: ConnectionDoctorFix?): ConnectionDoctorReport {
        results += ConnectionDoctorResult(failed, ConnectionDoctorStatus.Failed, line)
        ConnectionDoctorStages.drop(ConnectionDoctorStages.indexOf(failed) + 1).forEach { results += ConnectionDoctorResult(it, ConnectionDoctorStatus.Skipped, "Earlier check failed") }
        return ConnectionDoctorReport(results.toList(), fix)
    }
    // Reconnect is only for an app that is not connected: a connected one keeps its live connection and rechecks instead.
    // Read when the button is chosen: the app can connect while the doctor asks.
    fun retry() = if (connected()) ConnectionDoctorFix.CheckNow else ConnectionDoctorFix.Reconnect

    val answer = try { ask() } catch (error: kotlinx.coroutines.CancellationException) { throw error } catch (error: Throwable) { ConnectionDoctorAnswer(error = error) }
    val status = answer.status ?: run {
        val failure = classify(answer.error)
        return report(ConnectionDoctorStage.Connection, failure.line, failure.fix)
    }
    pass(ConnectionDoctorStage.Connection, "Connected")

    val signedIn = try { signIn() } catch (error: kotlinx.coroutines.CancellationException) { throw error } catch (_: Throwable) { false }
    when (connectionGatewayOutcome(status)) {
        ConnectionGatewayOutcome.Running -> pass(ConnectionDoctorStage.Hermes, "Running")
        ConnectionGatewayOutcome.Restarting -> return report(ConnectionDoctorStage.Hermes, "Hermes is restarting. Try again in a moment.", retry())
        ConnectionGatewayOutcome.Stopped -> return report(ConnectionDoctorStage.Hermes, "Hermes isn't running on your computer", when {
            !signedIn -> ConnectionDoctorFix.SignIn
            canRestart -> ConnectionDoctorFix.RestartGateway
            else -> retry()
        })
        ConnectionGatewayOutcome.Unknown -> return report(ConnectionDoctorStage.Hermes, "Hermes is reconnecting. Try again in a moment.", retry())
    }

    if (!signedIn) return report(ConnectionDoctorStage.SignIn, "Sign-in is missing", ConnectionDoctorFix.SignIn)
    pass(ConnectionDoctorStage.SignIn, "Sign-in is valid")
    // Everything the doctor asked answered, and the app is still not connected: only the app's own connect can close that gap.
    if (!connected()) return ConnectionDoctorReport(results.toList(), ConnectionDoctorFix.Reconnect)
    return ConnectionDoctorReport(results.toList(), null)
}
