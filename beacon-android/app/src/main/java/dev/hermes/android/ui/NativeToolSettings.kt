@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.ui

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/** What a tool group or MCP server shows under its name in place of its description. */
internal enum class ToolPillKind { TestFailed, Tested, FromPlugin, SetupNeeded, NotTested }
internal data class ToolPill(val kind: ToolPillKind, val status: SettingsStatus, val count: Int = 0)

/**
 * The one state a row calls out: a failed or passed MCP test first, then a group a plugin manages, then a group that still needs setup.
 * [testedTools] is the tool count of a passed test (null before any test), and null is returned when the row has nothing to flag.
 */
internal fun toolRowPill(mcp: Boolean, managedByPlugin: Boolean, configured: Boolean, testedTools: Int?, testFailed: Boolean): ToolPill? = when {
    mcp && testFailed -> ToolPill(ToolPillKind.TestFailed, SettingsStatus.Error)
    mcp && testedTools != null -> ToolPill(ToolPillKind.Tested, SettingsStatus.Ok, testedTools)
    managedByPlugin -> ToolPill(ToolPillKind.FromPlugin, SettingsStatus.Off)
    !mcp && !configured -> ToolPill(ToolPillKind.SetupNeeded, SettingsStatus.Attention)
    else -> null
}

/** What sits next to an MCP server's Test button, from the test result already loaded: a failure, the tools a passed test found, or that none has run. */
internal fun mcpTestPill(testedTools: Int?, testFailed: Boolean): ToolPill = when {
    testFailed -> ToolPill(ToolPillKind.TestFailed, SettingsStatus.Error)
    testedTools != null -> ToolPill(ToolPillKind.Tested, SettingsStatus.Ok, testedTools)
    else -> ToolPill(ToolPillKind.NotTested, SettingsStatus.Off)
}

/**
 * The record the page draws with one switch moved: [rowsKey] is "items" for tools and "servers" for MCP. The answer in `data` is not
 * changed in place (the background refresh replaces it wholesale); null means the record or that row is not there.
 */
internal fun toolRecordSwitched(record: JSONObject?, rowsKey: String, name: String, enabled: Boolean): JSONObject? {
    val rows = record?.optJSONArray(rowsKey) ?: return null
    var found = false
    val next = JSONArray()
    for (index in 0 until rows.length()) {
        val row = rows.optJSONObject(index) ?: continue
        if (row.string("name") == name) {
            found = true
            next.put(row.shallowCopy().put("enabled", enabled))
        } else next.put(row)
    }
    return if (found) record.shallowCopy().put(rowsKey, next) else null
}

/** A copy the switch can change without parsing every row again: nested values are shared and never written. */
private fun JSONObject.shallowCopy(): JSONObject {
    val copy = JSONObject()
    val names = keys()
    while (names.hasNext()) {
        val key = names.next()
        copy.put(key, get(key))
    }
    return copy
}

@Composable private fun toolPillText(pill: ToolPill, plugin: String): String = when (pill.kind) {
    ToolPillKind.NotTested -> uiText("Not tested")
    ToolPillKind.TestFailed -> uiText("Test failed")
    ToolPillKind.Tested -> if (pill.count == 1) uiText("1 tool") else uiText("{0} tools").replace("{0}", "${pill.count}")
    ToolPillKind.FromPlugin -> uiText("From {0}").replace("{0}", plugin)
    ToolPillKind.SetupNeeded -> uiText("Setup needed")
}

/**
 * Tool groups and MCP servers for the open profile. The same page opens in Settings and in the chat's Tools sheet, so it is a plain
 * [SettingsList] with no header of its own; [containedActions] only marks the sheet, whose rows already clear 48dp.
 */
@Composable internal fun NativeToolSettings(vm: BeaconViewModel, mcp: Boolean = false, @Suppress("UNUSED_PARAMETER") containedActions: Boolean = false) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val key = if (mcp) "native-mcp" else "native-tools"
    // Only this page's own record and the per-server test rows; another screen read must not
    // recompose the page.
    val record = vm.dataValue(key)
    val all = vm.data.collectAsStateWithLifecycle()
    val tests = remember(all) { derivedStateOf(structuralEqualityPolicy()) { all.value.filterKeys { key -> key.startsWith("mcp-test:") } } }.value
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val path = if (mcp) "/api/mcp/servers" else "/api/tools/toolsets"
    val loading = key in refreshing
    val client = vm.client
    var search by rememberSaveable(ui.origin, ui.owner, ui.profile, mcp) { mutableStateOf("") }
    var busy by remember(client, ui.origin, ui.owner, ui.profile, mcp) { mutableStateOf("") }
    var error by remember(client, ui.origin, ui.owner, ui.profile, mcp) { mutableStateOf("") }
    var failedTests by remember(client, ui.origin, ui.owner, ui.profile, mcp) { mutableStateOf(emptySet<String>()) }
    var opened by remember(client, ui.origin, ui.owner, ui.profile, mcp) { mutableStateOf("") }
    val couldNotFinish = uiText("Couldn't finish. Try again.")
    val notConfirmed = uiText("Hermes didn't confirm. Refresh to check.")
    val couldNotSave = uiText(if (mcp) "Couldn't save the MCP server. Try again." else "Couldn't save the tool change. Try again.")
    fun refresh(force: Boolean = true) { error = ""; vm.load(key, path, mapOf("profile" to ui.profile), force = force) }
    LaunchedEffect(path, ui.origin, ui.owner, ui.profile, ui.connected, client) { refresh(force = false) }
    // A save runs on after the window closes; this says whether its own error line is still on screen.
    val shown = remember(mcp) { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(mcp) { onDispose { shown.set(false) } }
    fun operate(name: String, enabled: Boolean? = null) {
        // The switch moves in the view model's record before the request starts; Hermes' next answer replaces it.
        if (enabled != null) {
            if (vm.client == null) { vm.notice("Reconnect before saving changes."); return }
            busy = name; error = ""
            vm.setToolEnabled(key, mcp, name, enabled,
                onFailure = { error = couldNotFinish; if (!shown.get()) vm.notice(couldNotSave) },
                onDone = { if (busy == name) busy = "" },
            )
            return
        }
        val active = vm.client ?: run { vm.notice("Reconnect before saving changes."); return }
        val c = active.detached()
        busy = name; error = ""
        vm.viewModelScope.launch {
            try {
                val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
                val operation = if (mcp) "$path/$encoded/test" else "$path/$encoded"
                val response = c.nativeGet(operation, mapOf("profile" to c.auth.profile), method = "POST", data = json())
                require(response.optBoolean("ok")) { notConfirmed }
                if (vm.client === active) {
                    failedTests = failedTests - name; vm.storeData("mcp-test:$name", response)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (vm.client === active) {
                error = couldNotFinish; failedTests = failedTests + name; if (!shown.get()) vm.notice(couldNotSave)
            } }
            finally { c.closeNative(); if (vm.client === active) busy = "" }
        }
    }
    val problem = error.ifBlank { recordError(record) }
    val rows = record?.rows(if (mcp) "servers" else "items").orEmpty().filter { search.isBlank() || (it.string("name") + it.string("label") + it.string("description")).contains(search, true) }
    val retry = uiText("Retry")
    val idle = busy.isBlank() && !loading
    SettingsList(refreshing = loading && record != null, testTag = if (mcp) "mcp-settings" else "tool-settings") {
        item(key = "search") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                SettingsSearchField(search, { search = it }, uiText(if (mcp) "Search MCP servers" else "Search tools"), Modifier.weight(1f), testTag = "tools-search")
                SettingsIconButton(Icons.Rounded.Refresh, uiText(if (mcp) "Refresh MCP servers" else "Refresh tools"), { refresh() }, Modifier.testTag("tools-refresh"), enabled = idle)
            }
        }
        item(key = "list") {
            val empty = record != null && rows.isEmpty() && problem.isBlank()
            SettingsSection(footer = if (mcp && empty && search.isBlank()) uiText("Add servers on your computer") else "", testTag = if (mcp) "mcp-list" else "tools-list") {
                if (record == null && problem.isBlank()) SettingsSkeletonRows(3)
                if (problem.isNotBlank()) {
                    // With a saved copy the rows stay and the line says the refresh failed; with none, the line is the page.
                    SettingsErrorRow(if (error.isNotBlank() || rows.isEmpty()) problem else uiText("Couldn't refresh"), { refresh() }, retry, retryTestTag = "tools-retry")
                    if (rows.isNotEmpty()) SettingsDivider()
                }
                if (empty) when {
                    search.isNotBlank() -> SettingsEmpty(uiText("No matches"), Icons.Rounded.SearchOff, action = SettingsAction(uiText("Clear search"), { search = "" }))
                    mcp -> SettingsEmpty(uiText("No MCP servers"), Icons.Rounded.Hub, action = SettingsAction(uiText("Refresh"), { refresh() }))
                    else -> SettingsEmpty(uiText("No tools yet"), Icons.Rounded.Build, action = SettingsAction(uiText("Refresh"), { refresh() }))
                }
                rows.forEachIndexed { index, row ->
                    val name = row.string("name")
                    if (index > 0) SettingsDivider()
                    val test = if (mcp) tests["mcp-test:$name"]?.takeIf { row.optBoolean("enabled") } else null
                    val tools = if (mcp) test?.rows("tools")?.map { it.string("name") }.orEmpty() else row.optJSONArray("tools")?.strings().orEmpty()
                    // A quiet refresh leaves the switches usable; only the row being saved shows its own spinner.
                    ToolRow(row, mcp, saving = busy == name, enabled = busy.isBlank() || busy == name, idle = idle,
                        testedTools = test?.takeIf { it.optBoolean("ok") }?.rows("tools")?.size, testFailed = name in failedTests,
                        tools = tools, expanded = opened == name, onExpand = { opened = if (opened == name) "" else name },
                        onToggle = { operate(name, it) }, onTest = { operate(name) })
                }
            }
        }
        if (!mcp) item(key = "more") {
            val browseCommands = { vm.closeCatalog(); vm.loadSlashCatalog(); vm.more("Commands") }
            SettingsSection(title = uiText("More"), testTag = "tools-more-section") {
                SettingsNavRow(uiText("Chat commands"), browseCommands, icon = Icons.Rounded.Terminal, minHeight = SettingsKit.RowMinHeight, testTag = "tools-commands")
            }
        }
    }
}

private val ToolIdentifierList = Regex("^[a-z0-9_]+(, [a-z0-9_]+)*$")

/**
 * The line under a tool group's name: its description, except when that is only a list of function names ("web_search, web_extract"),
 * which means nothing to a reader and which "View tools" already shows (so it holds back only while [hasToolList]).
 */
internal fun toolRowSummary(description: String, hasToolList: Boolean): String =
    if (hasToolList && ToolIdentifierList.matches(description.trim())) "" else description

/** One tool group or server: its switch with a state pill, then Test and View tools under the name. */
@Composable private fun ToolRow(
    row: JSONObject, mcp: Boolean, saving: Boolean, enabled: Boolean, idle: Boolean, testedTools: Int?, testFailed: Boolean,
    tools: List<String>, expanded: Boolean, onExpand: () -> Unit, onToggle: (Boolean) -> Unit, onTest: () -> Unit,
) {
    val name = row.string("name")
    val managedByPlugin = row.string("source") == "plugin"
    // An MCP server's test result sits next to Test; under the name stays only what describes the server itself (one a plugin manages).
    val pill = toolRowPill(mcp, managedByPlugin, row.optBoolean("configured"), testedTools.takeIf { !mcp }, testFailed && !mcp)
    val testPill = if (mcp) mcpTestPill(testedTools, testFailed) else null
    val motion = rememberNativeMotionEnabled()
    Column(Modifier.fillMaxWidth().animateContentSize(tween(if (motion) 200 else 0))) {
        SettingsSwitchRow(row.string("label", name), row.optBoolean("enabled"), onToggle, icon = if (mcp) Icons.Rounded.Hub else Icons.Rounded.Build,
            summary = if (mcp) row.string("description") else toolRowSummary(row.string("description"), tools.isNotEmpty()), status = pill?.status, statusLabel = pill?.let { toolPillText(it, row.string("plugin")) }.orEmpty(),
            enabled = enabled && !managedByPlugin, busy = saving, testTag = "tool-row:$name")
        // Wrapping, so Test, its result and View tools stay whole at large text instead of pushing each other off the row.
        if (mcp || tools.isNotEmpty()) FlowRow(Modifier.fillMaxWidth().padding(start = SettingsKit.DividerStart - 12.dp, end = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            if (mcp) {
                val testLabel = uiText("Test")
                TextButton(onClick = onTest, enabled = idle, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("tool-test:$name").semantics { contentDescription = "$testLabel $name" }) { Text(testLabel) }
                testPill?.let { SettingsStatusPill(it.status, toolPillText(it, ""), testTag = "tool-test-result:$name") }
            }
            if (tools.isNotEmpty()) {
                val stateText = uiText(if (expanded) "Expanded" else "Collapsed")
                TextButton(onClick = onExpand, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("tool-expand:$name").semantics { stateDescription = stateText }) {
                    Text(if (expanded) uiText("Hide tools") else "${uiText("View tools")} · ${tools.size}")
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.padding(start = 4.dp).size(18.dp))
                }
            }
        }
        if (expanded && tools.isNotEmpty()) FlowRow(Modifier.fillMaxWidth().padding(start = SettingsKit.DividerStart, end = 16.dp, bottom = 12.dp).testTag("tool-names:$name"),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            tools.forEach { SettingsBadge(it) }
        }
    }
}
