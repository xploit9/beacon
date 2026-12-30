package dev.hermes.android.ui

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.ConnectionDoctorAnswer
import dev.hermes.android.data.ConnectionDoctorFailure
import dev.hermes.android.data.ConnectionDoctorFix
import dev.hermes.android.data.ConnectionDoctorReport
import dev.hermes.android.data.ConnectionDoctorStage
import dev.hermes.android.data.ConnectionDoctorStatus
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.ReachNetwork
import dev.hermes.android.data.TailscaleHint
import dev.hermes.android.data.connectionSignInValid
import dev.hermes.android.data.gatewayRestartNotice
import dev.hermes.android.data.readReachNetwork
import dev.hermes.android.data.requestNeverSent
import dev.hermes.android.data.runConnectionDoctor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private const val CONNECTION_DOCTOR_PROBE_TIMEOUT_MS = 15_000L
/** A cold Hermes takes 15-30 s to answer after a restart. */
private const val CONNECTION_DOCTOR_RECHECK_MS = 30_000L
private const val CONNECTION_DOCTOR_RECHECK_DELAY_MS = 1_000L
/** 296: Tailscale needs a moment to bring the tunnel back. */
private const val CONNECTION_DOCTOR_TAILSCALE_SETTLE_MS = 3_000L

@Composable internal fun ConnectionDoctorPage(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var report by remember { mutableStateOf<ConnectionDoctorReport?>(null) }
    var checking by remember { mutableStateOf(true) }
    var restarting by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var running by remember { mutableStateOf<Job?>(null) }

    /** One check at a time: a newer one takes the place of the one on screen, and a restart keeps its own until it lands. */
    fun start(work: suspend () -> Unit) { running?.cancel(); running = scope.launch { work() } }

    fun check() {
        // A restart in flight is not thrown away by coming back to the app, and its button stays busy until the rechecks end.
        if (restarting) return
        checking = true; notice = ""
        start {
            report = connectionDoctorCheck(vm, context)
            checking = false
        }
    }

    /** Asks until Hermes runs or [waitMs] is over and shows only that last answer: what comes back says wrong things on the way. */
    suspend fun recheck(waitMs: Long) {
        val end = SystemClock.elapsedRealtime() + waitMs
        while (true) {
            val next = connectionDoctorCheck(vm, context)
            val runs = next.results.any { it.stage == ConnectionDoctorStage.Hermes && it.status == ConnectionDoctorStatus.Passed }
            if (runs) notice = ""
            if (runs || SystemClock.elapsedRealtime() >= end) { report = next; break }
            delay(CONNECTION_DOCTOR_RECHECK_DELAY_MS)
        }
        restarting = false
    }

    /** Hermes' own restart starts a stopped gateway, then the doctor rechecks until it answers or the wait ends. */
    fun restartGateway() {
        val active = vm.client
        if (active == null) {
            vm.connect(vm.ui.value.origin)
            return
        }
        val past = notice == RESTART_HELD_BY_JOB // the same button again goes past the job the line names
        checking = false; restarting = true; notice = ""
        start {
            // Hermes cuts running replies for this restart, so a gateway that came back since the page asked is left alone.
            val fresh = connectionDoctorCheck(vm, context)
            if (fresh.fix != ConnectionDoctorFix.RestartGateway) { report = fresh; restarting = false; return@start }
            // No profile: this restarts the gateway the doctor just checked, which is Hermes' own default one.
            val run = executeNativeServerAction(active, "/api/gateway/restart", withProfile = false, force = past) { }
            notice = gatewayRestartNotice(run)
            recheck(if (run.succeeded || run.alreadyRunning) CONNECTION_DOCTOR_RECHECK_MS else 0)
        }
    }

    /** 296: Tailscale's own off-and-on, then the check again once the tunnel had time to come back. */
    fun restartTailscale() {
        if (!TailscaleHint.restart(context)) TailscaleHint.launch(context)?.let { open -> runCatching { context.startActivity(open) } }
        checking = false; restarting = true; notice = ""
        start {
            delay(CONNECTION_DOCTOR_TAILSCALE_SETTLE_MS)
            vm.checkHermesReach(now = true)
            recheck(CONNECTION_DOCTOR_RECHECK_MS)
        }
    }

    LifecycleResumeEffect(context, ui.origin, ui.owner, ui.connected, ui.authenticated, ui.profile, vm.client) {
        check()
        onPauseOrDispose { }
    }
    // Hermes can come back by itself while the page is open: the banner goes then, and so does the red.
    val unreachable = ui.origin in HermesReach.origins.collectAsStateWithLifecycle().value
    LaunchedEffect(unreachable) { if (!unreachable && report?.fix != null) check() }

    ConnectionDoctorScreen(
        report = report,
        checking = checking,
        restarting = restarting,
        notice = notice,
        onBack = vm::backFromSettings,
        onRefresh = ::check,
        onFix = {
            when (report?.fix) {
                ConnectionDoctorFix.NetworkSettings -> openNetworkSettings(context)
                ConnectionDoctorFix.OpenTailscale -> TailscaleHint.launch(context)?.let { open -> runCatching { context.startActivity(open) } }
                ConnectionDoctorFix.RestartTailscale -> restartTailscale()
                ConnectionDoctorFix.Reconnect -> vm.connect(vm.ui.value.origin)
                ConnectionDoctorFix.CheckNow -> check()
                ConnectionDoctorFix.RestartGateway -> restartGateway()
                ConnectionDoctorFix.SignIn -> vm.signIn(context)
                null -> Unit
            }
        },
    )
}

/**
 * 219: Hermes is not running: a 502 (the server or tailnet address in front answered, nothing behind it did) or a refused connection.
 * One rule for set-up and the Connection doctor.
 */
internal fun hermesNotRunning(error: Throwable?): Boolean {
    val causes = generateSequence(error) { it.cause }.toList()
    return when (causes.filterIsInstance<ApiFailure>().firstOrNull()?.status) {
        502 -> true
        null -> causes.any { it is java.net.ConnectException && it.message.orEmpty().contains("refused", ignoreCase = true) }
        else -> false
    }
}

/** What the owner reads when Hermes did not answer: the banner's own words and button, against a request that really failed. */
internal fun connectionDoctorFailure(error: Throwable?, origin: String, network: ReachNetwork, connected: Boolean = false): ConnectionDoctorFailure {
    val causes = generateSequence(error) { it.cause }.toList()
    val status = causes.filterIsInstance<ApiFailure>().firstOrNull()?.status
    val certificate = causes.any { it is javax.net.ssl.SSLException }
    // Reconnect is only for an app that is not connected: a connected one keeps its live connection and rechecks instead.
    val retry = if (connected) ConnectionDoctorFix.CheckNow else ConnectionDoctorFix.Reconnect
    val cause = offlineBannerCause(
        origin, network, loading = false, connected = false, cantReach = true, coldStall = false, nearbyLine = null,
        tailscaleStuck = TailscaleHint.stuck(origin, network),
    )
    // Hermes was reached and the answer broke off. A timeout is left out: a stuck tunnel ends in one too.
    val broken = error != null && !requestNeverSent(error) && causes.none { it is java.io.InterruptedIOException }
    return when {
        // Anything Hermes or the server answered is its own problem; only a request that got no answer asks the network.
        hermesNotRunning(error) -> ConnectionDoctorFailure("Hermes isn't running on your computer", retry)
        status == 503 || status == 504 -> ConnectionDoctorFailure("Hermes is reconnecting. Try again in a moment.", retry)
        status != null -> ConnectionDoctorFailure("Hermes isn't answering yet. Try again in a moment.", retry)
        certificate -> ConnectionDoctorFailure("Can't connect securely. Check the address and the server's certificate.", retry)
        cause == OfflineBannerCause.TailscaleOff -> ConnectionDoctorFailure("Tailscale is off", ConnectionDoctorFix.OpenTailscale)
        cause == OfflineBannerCause.NoInternet -> ConnectionDoctorFailure("You're offline", ConnectionDoctorFix.NetworkSettings)
        broken -> ConnectionDoctorFailure("Hermes isn't answering yet. Try again in a moment.", retry)
        cause == OfflineBannerCause.TailscaleStuck -> ConnectionDoctorFailure("Your computer may be asleep, or Tailscale is stuck.", ConnectionDoctorFix.RestartTailscale)
        else -> ConnectionDoctorFailure("Can't reach Hermes · check your connection", retry)
    }
}

@Composable internal fun ConnectionDoctorScreen(
    report: ConnectionDoctorReport?, checking: Boolean, notice: String,
    onBack: () -> Unit, onFix: () -> Unit, onRefresh: () -> Unit = {}, restarting: Boolean = false,
) {
    val fixLabel = report?.fix?.let { uiText(if (notice == RESTART_HELD_BY_JOB) "Restart" else it.label) }.orEmpty()
    val busy = checking || restarting
    Column(Modifier.fillMaxSize()) {
        Header(uiText("Connection doctor"), back = onBack, menu = LocalOpenNavigationMenu.current, titleMaxLines = 2, actions = {
            SettingsIconButton(Icons.Rounded.Refresh, uiText("Check connection stages"), onRefresh, enabled = !busy)
        })
        SettingsList(Modifier.weight(1f), refreshing = busy && report != null, testTag = "connection-doctor-page") {
            if (report?.fix != null || notice.isNotBlank() || report == null) item {
                SettingsSection(testTag = "connection-doctor-action") {
                    report?.fix?.let {
                        SettingsActionRow(
                            label = fixLabel,
                            onClick = onFix,
                            enabled = !busy,
                            busy = busy,
                            busyLabel = uiText(if (restarting) "Restarting…" else "Checking connection..."),
                            valueMaxLines = 3,
                            testTag = "connection-doctor-fix",
                        )
                    }
                    // From here a sleeping computer looks just like a stuck tunnel.
                    if (report?.fix == ConnectionDoctorFix.RestartTailscale) DoctorNote("Check that the Hermes computer is on.", "connection-doctor-computer")
                    if (report == null) {
                        DoctorNote("Checking connection...", "connection-doctor-checking")
                    }
                    if (notice.isNotBlank()) {
                        DoctorNote(notice, "connection-doctor-notice")
                    }
                }
            }
            item {
                SettingsSection(title = uiText("Check connection stages"), testTag = "connection-doctor-stages") {
                    if (report == null) {
                        SettingsSkeletonRows(3)
                    } else {
                        report.results.forEachIndexed { index, result ->
                            if (index > 0) SettingsDivider()
                            SettingsValueRow(
                                label = uiText(result.stage.label),
                                value = uiText(result.line),
                                status = connectionDoctorSettingsStatus(result.status),
                                statusLabel = uiText(result.status.label),
                                valueMaxLines = 6,
                                testTag = connectionDoctorStageTag(result.stage),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun DoctorNote(text: String, tag: String) = Text(
    uiText(text), Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp).testTag(tag),
    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
)

internal fun connectionDoctorStageTag(stage: ConnectionDoctorStage): String = when (stage) {
    ConnectionDoctorStage.Connection -> "connection-doctor-connection"; ConnectionDoctorStage.Hermes -> "connection-doctor-hermes"
    ConnectionDoctorStage.SignIn -> "connection-doctor-signin"
}

private fun connectionDoctorSettingsStatus(status: ConnectionDoctorStatus): SettingsStatus = when (status) {
    ConnectionDoctorStatus.Passed -> SettingsStatus.Ok; ConnectionDoctorStatus.Failed -> SettingsStatus.Error; ConnectionDoctorStatus.Skipped -> SettingsStatus.Off
}

private fun openNetworkSettings(context: Context) {
    val preferred = Intent(Settings.ACTION_WIRELESS_SETTINGS)
    val intent = preferred.takeIf { runCatching { it.resolveActivity(context.packageManager) }.getOrNull() != null } ?: Intent(Settings.ACTION_SETTINGS)
    runCatching { context.startActivity(intent) }
}

/** The app's own client asks, or a signed-out one for this address; one answer proves the whole path. */
private suspend fun probeStatus(vm: BeaconViewModel, origin: String): ConnectionDoctorAnswer {
    val client = withContext(Dispatchers.IO) {
        runCatching {
            vm.client?.detached() ?: vm.connectionDoctorClientFactoryForTest?.invoke(origin)
                ?: BeaconClient(AuthContext(origin, emptyList()), null, persistContext = false)
        }
    }.getOrElse { return ConnectionDoctorAnswer(error = it) }
    val readerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val reader = readerScope.async { client.nativeGet("/api/status") }
    return try {
        ConnectionDoctorAnswer(status = withTimeoutOrNull(CONNECTION_DOCTOR_PROBE_TIMEOUT_MS) { reader.await() })
    } catch (error: CancellationException) { throw error } catch (error: Throwable) { ConnectionDoctorAnswer(error = error) } finally {
        readerScope.cancel()
        runCatching { client.closeNative() }
    }
}

internal suspend fun connectionDoctorCheck(vm: BeaconViewModel, context: Context): ConnectionDoctorReport {
    val ui = vm.ui.value
    return runConnectionDoctor(
        ask = { probeStatus(vm, ui.origin) },
        classify = { error ->
            connectionDoctorFailure(error, ui.origin, withContext(Dispatchers.IO) { runCatching { readReachNetwork(context) }.getOrDefault(ReachNetwork()) }, connected = vm.ui.value.connected)
        },
        signIn = { probeSignIn(vm, ui.origin, ui.owner) },
        connected = { vm.ui.value.connected },
        canRestart = vm.client != null,
    )
}

private suspend fun probeSignIn(vm: BeaconViewModel, origin: String, owner: String): Boolean = withContext(Dispatchers.IO) {
    connectionSignInValid(runCatching { vm.app.auth.read(origin) }.getOrElse { AuthContext(origin, emptyList()) }, origin, owner)
}
