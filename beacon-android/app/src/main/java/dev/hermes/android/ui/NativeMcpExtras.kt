package dev.hermes.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Hub
import androidx.compose.material.icons.rounded.Undo
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.agentphone.WindowOverlayGuard
import dev.hermes.android.core.copy
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.McpOAuthFlow
import dev.hermes.android.data.McpToolFilter
import dev.hermes.android.data.NativeMcp
import dev.hermes.android.data.McpPendingRemovals.Receipt
import dev.hermes.android.data.parseMcpOAuth
import dev.hermes.android.data.parseMcpPaste
import dev.hermes.android.data.parseMcpToolFilter
import dev.hermes.android.data.mcpToolEnabled
import dev.hermes.android.data.toggleMcpTool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal class McpToolsUi(
    private val host: McpToolsHost,
    private val scope: CoroutineScope,
    private val key: String,
    private val path: String,
    private val serverScope: dev.hermes.android.core.Scope?,
) {
    var addOpen by mutableStateOf(false)
    /** Idea 288: closing over typed words asks first. */
    var leaving by mutableStateOf(false)
    var paste by mutableStateOf("")
    var busy by mutableStateOf("")
    private var localError by mutableStateOf("")
    var message: String
        get() = if (host.mcpRemovals.receipt(serverScope) == Receipt.Removed) "Removed" else ""
        private set(value) { host.mcpRemovals.clearReceipt(serverScope) }
    var error: String
        get() = if (host.mcpRemovals.receipt(serverScope) == Receipt.Failed) "Couldn't remove server" else localError
        private set(value) { host.mcpRemovals.clearReceipt(serverScope); localError = value }
    val undo get() = host.mcpRemovals.pending(serverScope)
    var oauth by mutableStateOf<McpOAuthFlow?>(null)
    private var toolOverride by mutableStateOf<Pair<String, McpToolFilter>?>(null)
    private var oauthJob: Job? = null

    fun openAdd() {
        if (busy.isNotBlank()) return
        addOpen = true
        leaving = false
        paste = ""
        error = ""
        message = ""
    }

    fun closeAdd() {
        if (busy.isNotBlank()) return
        if (paste.isNotBlank()) leaving = true else discardAdd()
    }

    fun discardAdd() {
        leaving = false
        addOpen = false
        paste = ""
    }

    /** Whether the page has a line to show about a server: without one the section is not drawn. */
    val hasStatus get() = message.isNotBlank() || error.isNotBlank() || undo != null || oauth != null

    fun add() {
        val active = host.client ?: run {
            error = "Reconnect to edit servers"
            return
        }
        if (busy.isNotBlank()) return
        val draft = runCatching { parseMcpPaste(paste) }.getOrElse {
            error = it.message ?: "Couldn't read the server"
            return
        }
        busy = "add"
        error = ""
        message = ""
        scope.launch {
            try {
                NativeMcp(active).add(draft)
                paste = ""
                addOpen = false
                refresh()
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                // Said even when a reconnect replaced the client meanwhile; what was pasted stays.
                error = "Couldn't add server"
            } finally {
                busy = ""
            }
        }
    }

    private fun refresh(): Job = host.load(key, path, force = true)

    /** A new client: what the old one was asked is let go. An add under way ends by itself. */
    fun clientChanged() {
        if (busy != "add") busy = ""
        toolOverride = null
        oauthJob?.cancel(); oauth = null
    }

    fun isHidden(name: String): Boolean = undo?.name == name

    fun filterFor(name: String, row: org.json.JSONObject): McpToolFilter =
        toolOverride?.takeIf { it.first == name }?.second ?: parseMcpToolFilter(row.opt("tools"))

    fun setTool(name: String, row: org.json.JSONObject, tool: String, enabled: Boolean) {
        val active = host.client ?: run {
            error = "Reconnect to edit servers"
            return
        }
        if (busy.isNotBlank()) return
        val next = toggleMcpTool(filterFor(name, row), tool, enabled)
        toolOverride = name to next
        busy = "tool:$name:$tool"
        error = ""
        message = ""
        host.jobScope.launch {
            try {
                val answer = NativeMcp(active).setToolEnabled(name, tool, enabled)
                check(answer.optBoolean("ok"))
                if (host.client === active) {
                    val tools = answer.optJSONObject("tools")
                    toolOverride = name to parseMcpToolFilter(tools)
                    host.data.value[key]?.let { record ->
                        val rows = org.json.JSONArray(record.rows("servers").map { server ->
                            if (server.string("name") == name) server.copy().put("tools", tools) else server
                        })
                        host.storeData(key, record.copy().put("servers", rows))
                    }
                    host.invalidate(active.scope, path)
                    refresh().join()
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                if (host.client === active) error = "Couldn't save tool"
            } finally {
                // A switch cut off by a reconnect ends late: it must not free an Add that runs by then.
                if (busy == "tool:$name:$tool") { toolOverride = null; busy = "" }
            }
        }
    }

    fun remove(row: org.json.JSONObject) {
        val active = host.client ?: return
        val owner = serverScope?.takeIf { it == active.scope } ?: return
        val name = row.string("name")
        if (name.isBlank() || row.string("source") == "plugin" || busy.isNotBlank() || undo != null) return
        message = ""
        error = ""
        val admission = active.capturedSignInAdmission()
        host.mcpRemovals.schedule(owner, name) {
            // 460: the account's client, not this page's, so a delete scheduled here is carried out after the owner leaves the page.
            val current = host.account ?: throw CancellationException()
            if (!current.scope.sameAccount(owner) || current.capturedSignInAdmission() !== admission) throw CancellationException()
            val scoped = active.detached()
            try {
                val confirmed = NativeMcp(scoped).remove(name).optBoolean("ok")
                if (confirmed) {
                    host.invalidate(owner, path)
                    host.client?.takeIf { it.scope == owner && it.capturedSignInAdmission() === admission }?.let { visible ->
                        host.data.value[key]?.let { record ->
                            val remaining = record.rows("servers").filterNot { it.string("name") == name }
                            host.storeData(key, record.copy().put("servers", org.json.JSONArray(remaining)))
                        }
                        refresh()
                    }
                }
                confirmed
            } finally {
                scoped.closeNative()
            }
        }
    }

    fun undoRemove() { serverScope?.let(host.mcpRemovals::undo) }

    fun startOAuth(name: String) {
        val active = host.client ?: run {
            error = "Reconnect to edit servers"
            return
        }
        if (busy.isNotBlank()) return
        busy = "oauth"
        error = ""
        message = ""
        scope.launch {
            try {
                val flow = parseMcpOAuth(NativeMcp(active).startOAuth(name))
                if (host.client === active) {
                    if (flow.flowId.isBlank()) {
                        error = "Couldn't start sign-in"
                    } else {
                        oauth = flow
                        pollOAuth(active, flow)
                    }
                }
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                if (host.client === active) error = "Couldn't start sign-in"
            } finally {
                if (host.client === active) busy = ""
            }
        }
    }

    private fun pollOAuth(active: dev.hermes.android.data.BeaconClient, started: McpOAuthFlow) {
        oauthJob?.cancel()
        oauthJob = scope.launch {
            var flow = started
            try {
                while (!flow.done && host.client === active) {
                    delay(1_000L)
                    flow = parseMcpOAuth(NativeMcp(active).oauthFlow(flow.flowId))
                    if (host.client === active) oauth = flow
                }
                if (flow.status == "approved" && host.client === active) refresh()
            } catch (failure: CancellationException) {
                throw failure
            } catch (_: Exception) {
                if (host.client === active) {
                    oauth = flow.copy(status = "error", error = "Couldn't check sign-in")
                }
            }
        }
    }

    fun cancelOAuth() {
        oauthJob?.cancel()
        oauthJob = null
        val flow = oauth ?: return
        oauth = null
        error = ""
        if (flow.done || flow.flowId.isBlank()) return
        val active = host.client ?: return
        scope.launch {
            runCatching { NativeMcp(active).cancelOAuth(flow.flowId) }
        }
    }
}

@Composable
internal fun McpAddSection(ui: McpToolsUi) {
    val uri = LocalUriHandler.current
    SettingsSection(title = uiText("MCP servers"), testTag = "mcp-add-section") {
        if (ui.message.isNotBlank()) {
            SettingsValueRow(
                uiText(ui.message),
                icon = Icons.Rounded.Hub,
                status = SettingsStatus.Ok,
                statusLabel = uiText(ui.message),
                testTag = "mcp-message",
            )
        }
        if (ui.error.isNotBlank()) {
            if (ui.message.isNotBlank()) SettingsDivider()
            SettingsValueRow(
                uiText(ui.error),
                icon = Icons.Rounded.Delete,
                status = SettingsStatus.Error,
                statusLabel = uiText(ui.error),
                testTag = "mcp-error",
            )
        }
        ui.undo?.let { removal ->
            if (ui.message.isNotBlank() || ui.error.isNotBlank()) SettingsDivider()
            SettingsValueRow(
                removal.name,
                value = uiText("Removing"),
                testTag = "mcp-undo-row",
            )
            SettingsActionRow(
                uiText("Undo"),
                ui::undoRemove,
                icon = Icons.Rounded.Undo,
                enabled = ui.busy.isBlank() && !removal.committing,
                testTag = "mcp-undo",
            )
        }
        ui.oauth?.let { flow ->
            if (ui.message.isNotBlank() || ui.error.isNotBlank() || ui.undo != null) SettingsDivider()
            SettingsValueRow(
                uiText("Sign in"),
                value = uiText(flow.oauthStatusLabel()),
                status = when (flow.status) { "approved" -> SettingsStatus.Ok; "error" -> SettingsStatus.Error; else -> SettingsStatus.Attention },
                statusLabel = uiText(flow.oauthStatusLabel()),
                testTag = "mcp-oauth-status",
            )
            if (flow.authorizationUrl.isNotBlank()) {
                SettingsActionRow(
                    uiText("Open sign-in"),
                    { runCatching { uri.openUri(flow.authorizationUrl) } },
                    enabled = ui.busy.isBlank(),
                    testTag = "mcp-oauth-open",
                )
            }
            SettingsActionRow(
                uiText("Cancel"),
                ui::cancelOAuth,
                enabled = ui.busy.isBlank(),
                testTag = "mcp-oauth-cancel",
            )
        }
    }
}

private fun McpOAuthFlow.oauthStatusLabel(): String = when (status) {
    "approved" -> "Connected"
    "error" -> "Couldn't connect"
    else -> "Waiting"
}

@Composable
internal fun McpCreateFab(ui: McpToolsUi) {
    BeaconCreateFab(uiText("Add server"), ui::openAdd, testTag = "mcp-add", enabled = ui.busy.isBlank() && ui.undo == null)
}

@Composable
internal fun McpPasteDialog(ui: McpToolsUi) {
    if (!ui.addOpen) return
    WindowOverlayGuard()
    if (ui.leaving) AlertDialog(
        onDismissRequest = { ui.leaving = false },
        title = { Text(uiText("Discard changes?")) },
        confirmButton = { TextButton(ui::discardAdd, Modifier.testTag("mcp-paste-discard")) { Text(uiText("Discard")) } },
        dismissButton = { TextButton({ ui.leaving = false }) { Text(uiText("Keep editing")) } },
    ) else AlertDialog(
        onDismissRequest = ui::closeAdd,
        title = { Text(uiText("Paste a server")) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    ui.paste,
                    { ui.paste = it.take(16384) },
                    Modifier.fillMaxWidth().testTag("mcp-paste-input"),
                    label = { Text(uiText("URL or JSON")) },
                    enabled = ui.busy.isBlank(),
                    minLines = 4,
                    maxLines = 8,
                    visualTransformation = PasswordVisualTransformation(),
                )
                if (ui.error.isNotBlank()) {
                    Text(uiText(ui.error), Modifier.testTag("mcp-paste-error"))
                }
            }
        },
        confirmButton = {
            TextButton(
                ui::add,
                Modifier.testTag("mcp-paste-add"),
                enabled = ui.paste.isNotBlank() && ui.busy.isBlank(),
            ) { Text(uiText("Add")) }
        },
        dismissButton = {
            TextButton(
                ui::closeAdd,
                Modifier.testTag("mcp-paste-cancel"),
                enabled = ui.busy.isBlank(),
            ) { Text(uiText("Cancel")) }
        },
    )
}

@Composable
internal fun McpRowActions(
    ui: McpToolsUi,
    row: org.json.JSONObject,
    enabled: Boolean,
) {
    val name = row.string("name")
    val canSignIn = row.string("transport") == "http" && row.string("auth") != "header"
    if (canSignIn) {
        SettingsActionRow(
            uiText("Sign in"),
            { ui.startOAuth(name) },
            enabled = enabled && ui.busy.isBlank(),
            busy = ui.busy == "oauth",
            busyLabel = uiText("Starting"),
            testTag = "mcp-oauth:${row.string("name")}",
        )
    }
    if (row.string("source") != "plugin") {
        SettingsActionRow(
            uiText("Remove"),
            { ui.remove(row) },
            icon = Icons.Rounded.Delete,
            enabled = enabled && ui.busy.isBlank() && ui.undo == null,
            testTag = "mcp-remove:${row.string("name")}",
        )
    }
}

@Composable
internal fun McpToolSwitches(
    ui: McpToolsUi,
    name: String,
    row: org.json.JSONObject,
    tools: List<String>,
    expanded: Boolean,
    enabled: Boolean,
) {
    if (!expanded || tools.isEmpty()) return
    val filter = ui.filterFor(name, row)
    Column(
        Modifier.fillMaxWidth().padding(start = SettingsKit.DividerStart, end = 16.dp, bottom = 12.dp)
            .testTag("mcp-tools:$name"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (filter.fixed) Text(uiText("Set by a pattern in Hermes"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        tools.distinct().forEach { tool ->
            SettingsSwitchRow(
                tool,
                mcpToolEnabled(filter, tool),
                { on -> ui.setTool(name, row, tool, on) },
                enabled = enabled && !filter.fixed && ui.busy.isBlank(),
                busy = ui.busy == "tool:$name:$tool",
                testTag = "mcp-tool:$name:$tool",
            )
        }
    }
}

@Composable
internal fun rememberMcpToolsUi(vm: BeaconViewModel, profile: String, key: String, path: String): McpToolsUi {
    val scope = rememberCoroutineScope()
    val host = remember(vm, profile) { BeaconMcpToolsHost(vm, profile) }
    val active = host.client
    // A reconnect has no client for a moment: the account it restores keeps what is pasted. An ended sign-in restores none.
    val owner = active?.scope ?: vm.restoredScope()?.takeIf { it.profile == profile }
    val ui = remember(host, owner, key, path) { McpToolsUi(host, scope, key, path, owner) }
    LaunchedEffect(ui, active) { ui.clientChanged() }
    return ui
}
