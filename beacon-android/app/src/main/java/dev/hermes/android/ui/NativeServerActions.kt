package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Healing
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.CHECKPOINT_PRUNE_ACTION
import dev.hermes.android.data.GATEWAY_RESTART_ACTION
import dev.hermes.android.data.NativeServerActionRun
import dev.hermes.android.data.NativeServerState
import dev.hermes.android.data.ServerActionOutputLines
import dev.hermes.android.data.ServerActionStatusLines
import dev.hermes.android.data.backupArchiveName
import dev.hermes.android.data.gatewayRestartNotice
import dev.hermes.android.data.parseServerActionStart
import dev.hermes.android.data.parseServerActionStatus
import dev.hermes.android.data.serverActionAfterTimeout
import dev.hermes.android.data.serverActionFailureText
import dev.hermes.android.data.serverActionNameForPath
import dev.hermes.android.updates.HermesPluginUpdater
import dev.hermes.android.updates.RestartResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

internal const val ServerActionPollMillis = 1_000L
internal const val ServerActionPollMax = 600
internal const val ServerActionRestartPollMax = 120
internal fun serverActionPollMax(name: String): Int = if (name == GATEWAY_RESTART_ACTION) ServerActionRestartPollMax else ServerActionPollMax

/** Screen-scoped action state, held above the lazy list so results and polling survive scrolling. */
internal class NativeServerActionsState(val scope: CoroutineScope) {
    var doctor by mutableStateOf(NativeServerActionRun())
    var audit by mutableStateOf(NativeServerActionRun())
    var checksBusy by mutableStateOf(false)
    var prune by mutableStateOf(NativeServerActionRun())
    var backup by mutableStateOf(NativeServerActionRun())
    var actionsBusy by mutableStateOf(false)
    var downloadBusy by mutableStateOf(false)
    var downloadResult by mutableStateOf("")
    var downloadError by mutableStateOf("")
    var gateway by mutableStateOf(NativeServerActionRun())
}

internal suspend fun executeNativeServerAction(
    active: BeaconClient,
    path: String,
    withProfile: Boolean = true,
    force: Boolean = false,
    publish: (NativeServerActionRun) -> Unit,
): NativeServerActionRun {
    val client = active.detached()
    val name = serverActionNameForPath(path)
    var run = NativeServerActionRun(busy = true)
    publish(run)
    try {
        if (name == GATEWAY_RESTART_ACTION) restartThroughPlugin(client, active.scope.profile, force, publish)?.let { return it }
        if (name.isNotBlank()) {
            try {
                val baseline = client.nativeGet("/api/actions/$name/status", mapOf("lines" to "1"))
                if (baseline.getString("name") == name && baseline.optBoolean("running")) {
                    run = NativeServerActionRun(name = name, alreadyRunning = true)
                    publish(run)
                    return run
                }
            } catch (e: ApiFailure) {
                if (e.status != 404) throw e
            }
        }
        val started = client.nativeGet(path, if (withProfile) mapOf("profile" to active.scope.profile) else emptyMap(), method = "POST", data = JSONObject())
        run = parseServerActionStart(started)
        publish(run)
        if (!run.accepted) return run
        repeat(serverActionPollMax(run.name)) {
            val status = client.nativeGet("/api/actions/${run.name}/status", mapOf("lines" to "$ServerActionStatusLines"))
            run = parseServerActionStatus(run, status)
            publish(run)
            if (!run.running) return run
            delay(ServerActionPollMillis)
        }
        run = serverActionAfterTimeout(run)
        publish(run)
        return run
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        run = run.copy(busy = false, running = false, lines = emptyList(), error = serverActionFailureText(e))
        publish(run)
        return run
    } finally {
        client.closeNative()
    }
}

/** 509: the words under Restart Hermes; the update page's promise that Beacon comes back to it by itself is not true here. */
internal const val RESTART_HELD_BY_JOB = "Hermes is busy. Restarting stops what it's doing."
private const val RESTART_HELD_BY_CALL = "Finish the call or answer the request first."

/**
 * 509: Beacon's plugin can tell when the new gateway answers, so a second restart starts a second one. Null: Hermes' own route, as
 * before (an older plugin, a plugin route that started nothing, or another profile shown than the one that route restarts).
 */
private suspend fun restartThroughPlugin(client: BeaconClient, profile: String, force: Boolean, publish: (NativeServerActionRun) -> Unit): NativeServerActionRun? {
    val plugin = HermesPluginUpdater(client)
    val target = try { plugin.version().restartProfile } catch (e: CancellationException) { throw e } catch (_: Exception) { "" }
    if (target != profile) return null
    val asked = NativeServerActionRun(name = GATEWAY_RESTART_ACTION, busy = true, running = true)
    publish(asked)
    val result = if (force) plugin.restartPastScheduledJob() else plugin.restart()
    if (result == RestartResult.Unavailable) return null
    val ended = asked.copy(busy = false, running = false)
    return when (result) {
        RestartResult.Completed -> ended.copy(exitCode = 0)
        RestartResult.Pending -> serverActionAfterTimeout(ended)
        RestartResult.CronRunning -> ended.copy(scheduledJob = true, error = RESTART_HELD_BY_JOB)
        RestartResult.Call -> ended.copy(error = RESTART_HELD_BY_CALL)
        RestartResult.Updating -> ended.copy(error = "Hermes is updating. Try again when it's done.")
        else -> ended.copy(error = "Hermes couldn't do that. Try again.")
    }.also(publish)
}

private fun serverActionRunner(
    vm: BeaconViewModel,
    scope: CoroutineScope,
    blocked: () -> Boolean,
    onBusy: (Boolean) -> Unit,
    onReload: () -> Unit = {},
    force: Boolean = false,
): (path: String, set: (NativeServerActionRun) -> Unit, reloadWhenDone: Boolean) -> Unit =
    { path, set, reloadWhenDone ->
        if (!blocked()) {
            val active = vm.client
            if (active == null) set(NativeServerActionRun(error = "Reconnect to Hermes"))
            else {
                onBusy(true)
                set(NativeServerActionRun(busy = true))
                scope.launch {
                    try {
                        val result = executeNativeServerAction(active, path, force = force) { set(it) }
                        if (reloadWhenDone && result.succeeded) onReload()
                    } finally {
                        onBusy(false)
                    }
                }
            }
        }
    }

internal fun serverActionStatus(run: NativeServerActionRun, running: String = "Running"): String = when {
    run.scheduledJob -> "" // held, not failed: the line under it says why
    run.alreadyRunning -> "Already running"
    run.busy || run.running -> running
    run.timedOut && run.name == GATEWAY_RESTART_ACTION -> run.error.ifBlank { "Didn't come back" }
    run.error.isNotBlank() -> "Failed"
    run.exitCode == 0 -> "Done"
    run.exitCode != null -> "Failed"
    else -> "Stopped"
}

internal fun pruneAborted(run: NativeServerActionRun): Boolean = run.name == CHECKPOINT_PRUNE_ACTION && run.lines.any { "Aborted." in it }

@Composable private fun NativeActionOutput(vm: BeaconViewModel, title: String, run: NativeServerActionRun, tag: String, onRetry: (() -> Unit)? = null) {
    if (!run.hasResult) return
    val retry = run.timedOut && onRetry != null
    val showLogs = run.logsOnly && !run.busy && !run.running && !retry
    // 158 (Must 4): a refused gateway restart prints a wall of profile notes, so the owner reads one sentence and no log line.
    val refused = run.name == GATEWAY_RESTART_ACTION && !run.succeeded && !run.timedOut && !run.busy && !run.running
    // Hermes asks before it drops a gone folder's versions, gets no answer from the phone, and frees nothing.
    val aborted = pruneAborted(run)
    val error = if (aborted) "Nothing was freed. A saved project folder can't be found." else if (refused && run.error.isBlank()) gatewayRestartNotice(run) else run.error.takeUnless { run.logsOnly && !retry }.orEmpty()
    val lines = if (refused || aborted) emptyList() else run.lines.takeUnless { run.logsOnly }.orEmpty()
    if (showLogs) {
        TextButton(onClick = { vm.more("Logs") }, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("$tag-open-logs")) {
            Text(uiText("Open logs"))
        }
        return
    }
    if (error.isBlank() && lines.isEmpty()) return
    SettingsSection(title = title, testTag = "$tag-section") {
        if (error.isNotBlank()) {
            SettingsValueRow(label = uiText("Result"), value = uiText(error), icon = Icons.Rounded.Security, valueMaxLines = 3, testTag = "$tag-error")
        }
        // A restart a scheduled job holds has a way past it.
        if (retry || run.scheduledJob) {
            if (error.isNotBlank()) SettingsDivider()
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                TextButton(onClick = { onRetry?.invoke() }, enabled = vm.client != null, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("$tag-retry")) {
                    Text(uiText(if (run.scheduledJob) "Restart" else "Try again"))
                }
            }
        }
        if (lines.isNotEmpty()) {
            if (error.isNotBlank() || retry) SettingsDivider()
            val text = remember(lines) { lines.takeLast(ServerActionOutputLines).joinToString("\n") }
            Box(Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(16.dp)) {
                SelectionContainer {
                    Text(text, Modifier.fillMaxWidth().testTag("$tag-output"), style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace).codeDirection())
                }
            }
        }
    }
}

@Composable internal fun NativeHealthChecks(
    vm: BeaconViewModel,
    state: NativeServerState,
    actions: NativeServerActionsState,
    onReload: () -> Unit,
) {
    val start = serverActionRunner(vm, actions.scope, { actions.checksBusy }, { actions.checksBusy = it }, onReload)
    val startPast = serverActionRunner(vm, actions.scope, { actions.checksBusy }, { actions.checksBusy = it }, onReload, force = true)
    val doctorLabel = uiText("Run checkup")
    val auditLabel = uiText("Security audit")
    val gatewayLabel = uiText("Restart Hermes")
    val restart = serverGatewayNeedsRestart(state)
    val idle = vm.client != null && !actions.checksBusy && !actions.doctor.busy && !actions.audit.busy && !actions.gateway.busy

    Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(SettingsKit.SectionGap)) {
        SettingsSection(testTag = "server-health-actions") {
            SettingsActionRow(
                label = doctorLabel,
                onClick = { start("/api/ops/doctor", { actions.doctor = it }, false) },
                icon = Icons.Rounded.Healing,
                value = if (actions.doctor.busy || actions.doctor.accepted || actions.doctor.error.isNotBlank()) uiText(serverActionStatus(actions.doctor)) else "",
                enabled = idle,
                busy = actions.doctor.busy,
                testTag = "server-health-doctor",
            )
            SettingsDivider()
            SettingsActionRow(
                label = auditLabel,
                onClick = { start("/api/ops/security-audit", { actions.audit = it }, false) },
                icon = Icons.Rounded.Security,
                value = if (actions.audit.busy || actions.audit.accepted || actions.audit.error.isNotBlank()) uiText(serverActionStatus(actions.audit)) else "",
                enabled = idle,
                busy = actions.audit.busy,
                testTag = "server-health-security-audit",
            )
            if (restart) {
                SettingsDivider()
                SettingsActionRow(
                    label = gatewayLabel,
                    onClick = { start("/api/gateway/restart", { actions.gateway = it }, true) },
                    icon = Icons.Rounded.PowerSettingsNew,
                    value = if (actions.gateway.busy || actions.gateway.accepted || actions.gateway.error.isNotBlank()) uiText(serverActionStatus(actions.gateway, "Restarting…")) else "",
                    enabled = idle,
                    busy = actions.gateway.busy,
                    testTag = "server-health-restart",
                )
            }
        }
        NativeActionOutput(vm, doctorLabel, actions.doctor, "server-health-doctor")
        NativeActionOutput(vm, auditLabel, actions.audit, "server-health-security-audit")
        NativeActionOutput(vm, gatewayLabel, actions.gateway, "server-health-restart", onRetry = {
            (if (actions.gateway.scheduledJob) startPast else start)("/api/gateway/restart", { actions.gateway = it }, true)
        })
    }
}

@Composable internal fun NativeBackupActions(vm: BeaconViewModel, actions: NativeServerActionsState, onReload: () -> Unit) {
    var pendingDownload by remember { mutableStateOf<Pair<BeaconClient, String>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val request = pendingDownload
        pendingDownload = null
        if (uri != null) {
            if (request == null || vm.client !== request.first) {
                actions.downloadBusy = false
                actions.downloadResult = ""
                actions.downloadError = "The profile changed. Download again."
            } else {
                actions.downloadResult = ""
                actions.downloadError = ""
                vm.viewModelScope.launch {
                    val client = request.first.detached()
                    try {
                        vm.exportDownload(client, uri, "/api/ops/backup/download", mapOf("archive" to request.second), 512L * 1024 * 1024)
                        if (vm.client === request.first) actions.downloadResult = backupArchiveName(request.second)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        runCatching { DocumentsContract.deleteDocument(vm.app.contentResolver, uri) }
                        if (vm.client === request.first) actions.downloadError = serverActionFailureText(e)
                    } finally {
                        client.closeNative()
                        actions.downloadBusy = false
                    }
                }
            }
        } else {
            actions.downloadBusy = false
        }
    }
    val start = serverActionRunner(vm, actions.scope, { actions.actionsBusy || actions.downloadBusy }, { actions.actionsBusy = it }, onReload)
    val saved = uiText("Saved")
    val pruneLabel = uiText("Free up space")
    val backupLabel = uiText("Create backup")
    val downloadLabel = uiText("Download backup")
    val idle = vm.client != null && !actions.actionsBusy && !actions.downloadBusy && !actions.prune.busy && !actions.backup.busy
    var confirmPrune by remember { mutableStateOf(false) }
    if (confirmPrune) SettingsConfirmDialog(pruneLabel, uiText("Older file versions are deleted."), pruneLabel,
        onConfirm = { confirmPrune = false; start("/api/ops/checkpoints/prune", { actions.prune = it }, true) },
        onDismiss = { confirmPrune = false }, confirmTestTag = "server-backup-prune-confirm")

    Column(verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(SettingsKit.SectionGap)) {
        SettingsSection(testTag = "server-backup-actions") {
            SettingsActionRow(
                label = pruneLabel,
                onClick = { confirmPrune = true },
                icon = Icons.Rounded.DeleteOutline,
                value = if (actions.prune.busy || actions.prune.accepted || actions.prune.error.isNotBlank()) uiText(serverActionStatus(actions.prune)) else "",
                enabled = idle,
                busy = actions.prune.busy,
                testTag = "server-backup-prune",
            )
            SettingsDivider()
            SettingsActionRow(
                label = backupLabel,
                onClick = { start("/api/ops/backup", { actions.backup = it }, false) },
                icon = Icons.Rounded.Save,
                value = if (actions.backup.busy || actions.backup.accepted || actions.backup.error.isNotBlank()) uiText(serverActionStatus(actions.backup)) else "",
                enabled = idle,
                busy = actions.backup.busy,
                testTag = "server-backup-create",
            )
            SettingsDivider()
            SettingsActionRow(
                label = downloadLabel,
                onClick = {
                    val active = vm.client
                    val archive = actions.backup.archive
                    if (active == null || !actions.backup.succeeded || archive.isBlank() || actions.downloadBusy || actions.actionsBusy) return@SettingsActionRow
                    pendingDownload = active to archive
                    actions.downloadBusy = true
                    actions.downloadResult = ""
                    actions.downloadError = ""
                    picker.launch(backupArchiveName(archive))
                },
                icon = Icons.Rounded.Download,
                value = when {
                    actions.downloadBusy -> ""
                    actions.downloadError.isNotBlank() -> uiText(actions.downloadError)
                    actions.downloadResult.isNotBlank() -> joinDots(saved, actions.downloadResult)
                    else -> ""
                },
                enabled = vm.client != null && actions.backup.succeeded && actions.backup.archive.isNotBlank() && !actions.downloadBusy && !actions.actionsBusy,
                busy = actions.downloadBusy,
                testTag = "server-backup-download",
            )
        }
        NativeActionOutput(vm, pruneLabel, actions.prune, "server-backup-prune")
        NativeActionOutput(vm, backupLabel, actions.backup, "server-backup-create")
    }
}
