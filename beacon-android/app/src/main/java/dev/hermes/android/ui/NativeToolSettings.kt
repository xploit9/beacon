@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.data.isMcpPattern
import dev.hermes.android.data.mcpTestKey
import dev.hermes.android.data.parseMcpToolFilter
import dev.hermes.android.data.settingsProfileKey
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

@Composable private fun toolPillText(pill: ToolPill, plugin: String): String = when (pill.kind) {
    ToolPillKind.NotTested -> uiText("Not tested")
    ToolPillKind.TestFailed -> uiText("Test failed")
    ToolPillKind.Tested -> if (pill.count == 1) uiText("1 tool") else pluralTextLookup()("{n} tools", pill.count)
    ToolPillKind.FromPlugin -> uiText("From {0}").replace("{0}", plugin)
    ToolPillKind.SetupNeeded -> uiText("Setup needed")
}

/**
 * Tool groups and MCP servers for the open profile. The same page opens in Settings and in the chat's Tools sheet, so it is a plain
 * [SettingsList] with no header of its own. [profile] is the
 * profile the page edits; blank means the one this chat is signed in as, which is what the chat's own sheet means.
 */
@Composable internal fun NativeToolSettings(vm: BeaconViewModel, mcp: Boolean = false, profile: String = "") {
    val ui by vm.ui.collectAsStateWithLifecycle()
    // 460: the page edits the profile it was opened for, through that profile's own client and under its own data key, never the
    // signed-in one's. The signed-in profile keeps the plain key the warm-up and the Settings list already read.
    val pageProfile = profile.ifBlank { ui.profile }
    val key = settingsProfileKey(if (mcp) "native-mcp" else "native-tools", pageProfile, ui.profile)
    val usageKey = settingsProfileKey(ToolUsageKey, pageProfile, ui.profile)
    fun pageClient() = vm.profileSettingsClient(pageProfile)
    fun testKey(name: String) = mcpTestKey(name, pageProfile, ui.profile)
    // Only this page's own record and the per-server test rows; another screen read must not
    // recompose the page.
    val record = vm.dataValue(key)
    val all = vm.data.collectAsStateWithLifecycle()
    val tests = remember(all) { derivedStateOf(structuralEqualityPolicy()) { all.value.filterKeys { key -> key.startsWith("mcp-test:") } } }.value
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val path = if (mcp) "/api/mcp/servers" else "/api/tools/toolsets"
    val loading = key in refreshing
    val client = pageClient()
    val mcpUi: McpToolsUi? = if (mcp) rememberMcpToolsUi(vm, pageProfile, key, path) else null
    var search by rememberSaveable(ui.origin, ui.owner, pageProfile, mcp) { mutableStateOf("") }
    var busy by remember(client, ui.origin, ui.owner, pageProfile, mcp) { mutableStateOf("") }
    var error by remember(client, ui.origin, ui.owner, pageProfile, mcp) { mutableStateOf("") }
    var failedTests by remember(client, ui.origin, ui.owner, pageProfile, mcp) { mutableStateOf(emptySet<String>()) }
    var opened by remember(client, ui.origin, ui.owner, pageProfile, mcp) { mutableStateOf("") }
    // 387/#7: how many times the owner has asked for a new order; a toggle does not ask, a refresh does.
    var orderedAt by remember(mcp) { mutableIntStateOf(0) }
    val couldNotFinish = uiText("Couldn't finish. Try again.")
    val notConfirmed = uiText("Hermes didn't confirm. Refresh to check.")
    val couldNotSave = uiText(if (mcp) "Couldn't save the MCP server. Try again." else "Couldn't save the tool change. Try again.")
    fun refresh(force: Boolean = true) { error = ""; orderedAt++; vm.loadSettingsProfile(key, path, pageProfile, force) }
    LaunchedEffect(path, ui.origin, ui.owner, pageProfile, ui.connected, client) { refresh(force = false) }
    // 387: one quiet read of the week's counts; a failure leaves the groups unranked rather than closing the page.
    LaunchedEffect(mcp, ui.origin, ui.owner, pageProfile, ui.connected, client) {
        if (!mcp && ui.connected && client != null) vm.loadSettingsProfile(usageKey, "/api/analytics/usage", pageProfile, force = false, query = mapOf("days" to "$ToolUsageDays"))
    }
    // A save runs on after the window closes; this says whether its own error line is still on screen.
    val shown = remember(mcp, pageProfile) { java.util.concurrent.atomic.AtomicBoolean(true) }
    DisposableEffect(mcp, pageProfile) { onDispose { shown.set(false) } }
    fun operate(name: String, enabled: Boolean? = null) {
        // The switch moves in the view model's record before the request starts; Hermes' next answer replaces it.
        if (enabled != null) {
            if (pageClient() == null) { vm.notice("Reconnect before saving changes."); return }
            busy = name; error = ""
            // 131: a switch drops the server's test answer, so its row closes and tests again when next opened.
            if (mcp && opened == name) opened = ""
            vm.setToolEnabled(mcp, name, enabled, pageProfile,
                onFailure = { error = couldNotFinish; if (!shown.get()) vm.notice(couldNotSave) },
                onDone = { if (busy == name) busy = "" },
            )
            return
        }
        val active = pageClient() ?: run { vm.notice("Reconnect before saving changes."); return }
        val c = active.detached()
        busy = name; error = ""
        vm.viewModelScope.launch {
            try {
                val encoded = if (mcp) dev.hermes.android.data.encodeMcpServerName(name) else URLEncoder.encode(name, "UTF-8").replace("+", "%20")
                val operation = if (mcp) "$path/$encoded/test" else "$path/$encoded"
                val response = c.nativeGet(operation, mapOf("profile" to c.auth.profile), method = "POST", data = json())
                require(response.optBoolean("ok")) { notConfirmed }
                if (pageClient() === active) {
                    failedTests = failedTests - name
                    // 131: only the tool names are kept, on the phone too, so the next visit and the next start show them at once.
                    val held = json("ok" to true, "tools" to JSONArray(response.rows("tools").map { json("name" to it.string("name")) }))
                    val account = vm.profileSettingsClient(ui.profile)?.scope
                    if (account != null) vm.keepScreen(account, testKey(name), held) else vm.storeData(testKey(name), held)
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { if (pageClient() === active) {
                error = couldNotFinish; failedTests = failedTests + name; if (!shown.get()) vm.notice(couldNotSave)
            } }
            finally { c.closeNative(); if (pageClient() === active && busy == name) busy = "" }
        }
    }
    val problem = error.ifBlank { recordError(record) }
    // A missing report leaves usage unknown. An empty successful week means zero use.
    val usageRecord = vm.dataValue(usageKey)
    val counts = remember(usageRecord) { weeklyToolCounts(usageRecord) }
    val reportedCounts = counts.takeIf { !mcp && usageRecord?.optJSONArray("tools") != null && recordError(usageRecord).isBlank() }
    val groups = record?.rows(if (mcp) "servers" else "items").orEmpty()
        .filterNot { mcp && mcpUi?.isHidden(it.string("name")) == true }
    val words = uiTextLookup()
    val matched = groups.filter { search.isBlank() || (it.string("name") + it.string("label") + (if (mcp) "" else words(toolGroupLabel(it))) + it.string("description")).contains(search, true) }
    // 387, and Root's #7: the order is settled once for the visit, so a switch that moves its own row in the record cannot slide a
    // different group under the finger that just used it. A refresh asks for a new order; the next visit is a new composition.
    val order = remember(mcp, orderedAt, counts, groups.size) { toolGroupOrder(groups, counts) }
    val rows = if (mcp) matched else rowsInOrder(matched, order)
    val idle = busy.isBlank() && !loading
    SettingsList(refreshing = loading && record != null, testTag = if (mcp) "mcp-settings" else "tool-settings", fab = if (mcpUi != null) ({ McpCreateFab(mcpUi) }) else null) {
        if (mcpUi?.hasStatus == true) item(key = "mcp-add") { McpAddSection(mcpUi) }
        item(key = "search") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                SettingsSearchField(search, { search = it }, uiText(if (mcp) "Search MCP servers" else "Search tools"), Modifier.weight(1f), testTag = "tools-search")
                SettingsIconButton(Icons.Rounded.Refresh, uiText(if (mcp) "Refresh MCP servers" else "Refresh tools"), { refresh() }, Modifier.testTag("tools-refresh"), enabled = idle)
            }
        }
        item(key = "list") {
            val empty = record != null && rows.isEmpty() && problem.isBlank()
            SettingsSection(footer = "", testTag = if (mcp) "mcp-list" else "tools-list") {
                if (record == null && problem.isBlank()) SettingsSkeletonRows(3)
                if (problem.isNotBlank()) {
                    // With a saved copy the rows stay and the line says the refresh failed; with none, the line is the page.
                    ReadErrorRow(if (error.isNotBlank() || rows.isEmpty() || problem in LostConnectionErrors) problem else "Couldn't refresh", { refresh() }, "tools-retry", saved = groups.isNotEmpty()) {
                        it()
                        if (rows.isNotEmpty()) SettingsDivider()
                    }
                }
                if (empty) when {
                    search.isNotBlank() -> SettingsEmpty(uiText("No matches"), Icons.Rounded.SearchOff, action = SettingsAction(uiText("Clear search"), { search = "" }))
                    mcp -> BeaconEmpty(
                        title = uiText("No MCP servers"), action = uiText("Refresh"), onAction = { refresh() },
                        ghost = { ToolGhostRow(Icons.Rounded.Hub, uiText("Calendar server")) },
                        testTag = "mcp-empty",
                    )
                    else -> BeaconEmpty(
                        title = uiText("No tools yet"), action = uiText("Refresh"), onAction = { refresh() },
                        ghost = { ToolGhostRow(Icons.Rounded.Build, uiText("Web search")) },
                        testTag = "tools-empty",
                    )
                }
                rows.forEachIndexed { index, row ->
                    val name = row.string("name")
                    if (index > 0) SettingsDivider()
                    val test = if (mcp) tests[testKey(name)]?.takeIf { row.optBoolean("enabled") } else null
                    val mcpFilter = if (mcp) mcpUi?.filterFor(name, row) ?: parseMcpToolFilter(row.opt("tools")) else null
                    val tools = if (mcp) {
                        // A pattern in a filter is not a tool's name.
                        (test?.rows("tools")?.map { it.string("name") }.orEmpty() + (mcpFilter?.include.orEmpty() + mcpFilter?.exclude.orEmpty()).filterNot(::isMcpPattern))
                            .filter(String::isNotBlank)
                            .distinct()
                    } else row.optJSONArray("tools")?.strings().orEmpty()
                    // A quiet refresh leaves the switches usable; only the row being saved shows its own spinner.
                    ToolRow(row, mcp, saving = busy == name, enabled = busy.isBlank() || busy == name, idle = idle,
                        glyph = toolFamilyGlyph(name, tools), uses = toolGroupUses(tools, reportedCounts),
                        testedTools = test?.takeIf { it.optBoolean("ok") }?.rows("tools")?.size, testFailed = name in failedTests,
                        tools = tools, expanded = opened == name, onExpand = {
                            opened = if (opened == name) "" else name
                            // 131: Hermes names a server's tools only by testing it, which starts its program, so only an opened row does.
                            if (mcp && opened == name && row.optBoolean("enabled") && busy != name) operate(name)
                        },
                        onToggle = { operate(name, it) }, onTest = { operate(name) }, mcpUi = mcpUi)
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
    if (mcp && mcpUi != null) McpPasteDialog(mcpUi)
}

/** 387: Hermes' weekly counts, per tool name, as the one figure a group row shows. */
internal const val ToolUsageDays = 7
internal const val ToolUsageKey = "native-tool-usage"

/** `/api/analytics/usage`'s `tools` rows into `tool -> count`; an answer without them is an empty map, never an invented zero. */
internal fun weeklyToolCounts(usage: JSONObject?): Map<String, Int> =
    usage?.rows("tools").orEmpty().mapNotNull { row ->
        val name = row.string("tool").takeIf(String::isNotBlank) ?: return@mapNotNull null
        name to row.optInt("count").coerceAtLeast(0)
    }.toMap()

/** What a group was used this week: the sum of Hermes' own counts for the tools it holds. */
internal fun toolGroupUses(tools: List<String>, counts: Map<String, Int>?): Int? =
    counts?.let { tools.sumOf { tool -> it[tool] ?: 0 } }

private fun String.hitsAny(vararg needles: String): Boolean = needles.any { contains(it) }

/** One glyph per tool family (idea 318), so the wall of wrenches becomes a page that reads by kind. */
internal fun toolFamilyGlyph(name: String, tools: List<String>): ImageVector {
    val key = (name + " " + tools.joinToString(" ")).lowercase()
    return when {
        key.hitsAny("browser", "playwright", "chrome") -> Icons.Rounded.Language
        key.hitsAny("web", "search", "browse") -> Icons.Rounded.TravelExplore
        key.hitsAny("terminal", "shell", "bash", "command", "process") -> Icons.Rounded.Terminal
        key.hitsAny("file", "folder", "disk") -> Icons.Rounded.FolderOpen
        key.hitsAny("image", "photo", "picture", "vision") -> Icons.Rounded.Image
        key.hitsAny("phone", "device", "android", "adb") -> Icons.Rounded.PhoneAndroid
        key.hitsAny("mail", "email", "message", "sms", "chat") -> Icons.Rounded.Mail
        key.hitsAny("memory", "recall", "remember") -> Icons.Rounded.Memory
        key.hitsAny("skill", "learn", "curator") -> Icons.Rounded.AutoAwesome
        key.hitsAny("kanban", "board", "task", "todo") -> Icons.Rounded.ViewKanban
        key.hitsAny("project", "worktree", "repo") -> Icons.Rounded.Workspaces
        key.hitsAny("cron", "schedule", "timer", "wait") -> Icons.Rounded.Schedule
        key.hitsAny("storage", "database", "sqlite", "state") -> Icons.Rounded.Storage
        key.hitsAny("git", "commit", "diff") -> Icons.Rounded.AccountTree
        key.hitsAny("code", "patch", "refactor") -> Icons.Rounded.Code
        key.hitsAny("canvas", "desktop", "screen") -> Icons.Rounded.Dashboard
        else -> Icons.Rounded.Build
    }
}

/** Hermes makes a plugin group's name from its key ("Beacon-Agent-Phone") and describes each with the plugin's one sentence; Beacon's own groups say what they do. */
private val BeaconToolGroups = mapOf("beacon" to "Calls", "beacon-phone" to "Phone access", "beacon-agent-phone" to "Agent phone", "beacon-interactive" to "What needs you", "beacon-mailbox" to "Watch for me")
internal fun toolGroupLabel(row: JSONObject): String = row.string("name").let { BeaconToolGroups[it] ?: row.string("label", it) }
/** The group's week in Hermes' own figure, or the plain truth that it has not run. */
internal fun toolUsageWords(uses: Int): String = if (uses > 0) "Used {0}× this week" else "Not used lately"

/** Groups ordered by what they did this week, enabled ones first: the page a reader opens to see what works. */
internal fun <T> toolRowsByUse(rows: List<T>, counts: Map<String, Int>, names: (T) -> List<String>, enabled: (T) -> Boolean, label: (T) -> String): List<T> =
    rows.sortedWith(
        compareByDescending<T> { enabled(it) }
            .thenByDescending { toolGroupUses(names(it), counts) }
            .thenBy { label(it).lowercase() },
    )

/** The order the page draws the groups in, as the names it holds for the visit: this is read once, never per record. */
internal fun toolGroupOrder(rows: List<JSONObject>, counts: Map<String, Int>): List<String> =
    toolRowsByUse(rows, counts, names = { row -> row.optJSONArray("tools")?.strings().orEmpty() },
        enabled = { row -> row.optBoolean("enabled") }, label = ::toolGroupLabel)
        .map { row -> row.string("name") }

/** [rows] in this visit's own order; a group the order does not hold (one Hermes added since) keeps its place at the end. */
internal fun rowsInOrder(rows: List<JSONObject>, order: List<String>): List<JSONObject> {
    val rank = order.withIndex().associate { (index, name) -> name to index }
    return rows.sortedBy { row -> rank[row.string("name")] ?: Int.MAX_VALUE }
}

private val ToolIdentifierList = Regex("^[a-z0-9_]+(, [a-z0-9_]+)*$")

/**
 * The line under a tool group's name: its description, except when that is only a list of function names ("web_search, web_extract"),
 * which means nothing to a reader and which "View tools" already shows (so it holds back only while [hasToolList]).
 */
internal fun toolRowSummary(description: String, hasToolList: Boolean): String =
    if (hasToolList && ToolIdentifierList.matches(description.trim())) "" else description

/** A tool or server row at rest: the page's own shape, with no switch target or semantics. */
@Composable private fun ToolGhostRow(icon: ImageVector, label: String) {
    Row(Modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeight).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        SettingsIconTile(icon)
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge.contentDirection(),
            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, maxLines = 2,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        Switch(checked = true, onCheckedChange = null)
    }
}

/** One tool group or server: its switch with a state pill, then Test and View tools under the name. */
@Composable private fun ToolRow(
    row: JSONObject, mcp: Boolean, saving: Boolean, enabled: Boolean, idle: Boolean, testedTools: Int?, testFailed: Boolean,
    tools: List<String>, expanded: Boolean, onExpand: () -> Unit, onToggle: (Boolean) -> Unit, onTest: () -> Unit,
    glyph: ImageVector = Icons.Rounded.Build, uses: Int? = null, mcpUi: McpToolsUi? = null,
) {
    val name = row.string("name")
    val managedByPlugin = row.string("source") == "plugin"
    // An MCP server's test result sits next to Test; under the name stays only what describes the server itself (one a plugin manages).
    val pill = toolRowPill(mcp, managedByPlugin, row.optBoolean("configured"), testedTools.takeIf { !mcp }, testFailed && !mcp)
    val testPill = if (mcp) mcpTestPill(testedTools, testFailed) else null
    val motion = rememberNativeMotionEnabled()
    Column(Modifier.fillMaxWidth().animateContentSize(tween(if (motion) BeaconMotion.Standard else 0))) {
        // 387: the group's own glyph, then what it did this week in Hermes' own count, before what it is for: the row's end may be cut. Idea 81: how many
        // tools the group holds rides the same line, and the chevron in the row opens their names, so no second button row doubles it.
        val summary = if (mcp) row.string("description") else listOf(
            uses?.let { count -> if (count > 0) uiText(toolUsageWords(count)).replace("{0}", "$count") else uiText(toolUsageWords(0)) }.orEmpty(),
            tools.size.takeIf { it > 0 }?.let { pluralTextLookup()("{n} tools", it) }.orEmpty(),
            if (name in BeaconToolGroups) "" else toolRowSummary(row.string("description"), tools.isNotEmpty()),
        ).filter(String::isNotBlank).joinDots()
        val shownName = if (mcp) row.string("label", name) else uiText(toolGroupLabel(row))
        SettingsSwitchRow(shownName, row.optBoolean("enabled"), onToggle, icon = if (mcp) Icons.Rounded.Hub else glyph,
            summary = summary, status = pill?.status, statusLabel = pill?.let { toolPillText(it, row.string("plugin")) }.orEmpty(),
            enabled = enabled && !managedByPlugin, busy = saving, testTag = "tool-row:$name",
            // A switched-on server opens before its tools are known: opening it is what asks.
            trailing = if (tools.isEmpty() && !(mcp && row.optBoolean("enabled"))) null else ({
                val stateText = uiText(if (expanded) "Expanded" else "Collapsed")
                // Should 1 of the S3 review: TalkBack reads what the button does and which group it belongs to, not "Collapsed, button".
                val buttonName = uiText(if (expanded) "Hide tools" else "View tools")
                IconButton(onClick = onExpand, enabled = true, modifier = Modifier.testTag("tool-expand:$name").semantics {
                    contentDescription = "$buttonName $shownName"; stateDescription = stateText
                }) {
                    Icon(if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, null, Modifier.size(20.dp))
                }
            }))
        // An MCP server's own Test, with its result beside it; nothing else needs a second row.
        if (mcp) FlowRow(Modifier.fillMaxWidth().padding(start = SettingsKit.DividerStart - 12.dp, end = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            val testLabel = uiText("Test")
            TextButton(onClick = onTest, enabled = idle, modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("tool-test:$name").semantics { contentDescription = "$testLabel $shownName" }) { Text(testLabel) }
            testPill?.let { SettingsStatusPill(it.status, toolPillText(it, ""), testTag = "tool-test-result:$name") }
        }
        if (mcp && mcpUi != null) McpRowActions(mcpUi, row, enabled = idle && !saving)
        if (expanded && tools.isNotEmpty()) {
            if (mcp && mcpUi != null) {
                McpToolSwitches(mcpUi, name, row, tools, expanded = true, enabled = idle && !saving)
            } else FlowRow(Modifier.fillMaxWidth().padding(start = SettingsKit.DividerStart, end = 16.dp, bottom = 12.dp).testTag("tool-names:$name"),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                tools.forEach { SettingsBadge(it) }
            }
        }
    }
}
