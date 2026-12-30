@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.os.SystemClock
import android.text.format.Formatter
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.automirrored.rounded.Logout
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.AppState
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.data.ConnectionDiary
import dev.hermes.android.data.HERMES_PAIRING_CACHE_KEY
import dev.hermes.android.data.MessageTextSizes
import dev.hermes.android.data.HermesPairingEvents
import dev.hermes.android.data.HermesPairingStore
import dev.hermes.android.data.appErrorText
import dev.hermes.android.data.cachedHermesPairing
import dev.hermes.android.data.PENDING_CHANGES_PATH
import dev.hermes.android.data.VoiceKeyStore
import dev.hermes.android.data.connectionDiary
import dev.hermes.android.data.dropNetworkWords
import dev.hermes.android.data.waitingCounts
import dev.hermes.android.push.KeepConnectedService
import dev.hermes.android.updates.AppUpdateScreen
import dev.hermes.android.updates.PluginRow
import dev.hermes.android.updates.PluginStatus
import dev.hermes.android.ui.terminal.HostTerminalPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/** One page padding for every Settings page. */
internal val SettingsPagePadding = 16.dp

/** One icon per destination; the drawer and the pages that open from a destination use the same one. */
internal val AssistantIcon = Icons.Rounded.Face
internal val ProfilesIcon = Icons.Rounded.SmartToy
internal val SkillsIcon = Icons.Rounded.AutoAwesome
internal val MemoryIcon = Icons.Rounded.Psychology

private fun settingsIcon(name: String): ImageVector = when (name) {
    "Voice & calls", "Beacon" -> Icons.Rounded.GraphicEq
    "Assistant" -> AssistantIcon
    "Appearance" -> Icons.Rounded.Palette
    "Privacy" -> Icons.Rounded.Lock
    "Chat", "Settings" -> Icons.Rounded.ChatBubbleOutline
    "Notifications & Keep connected", "Notifications" -> Icons.Rounded.NotificationsNone
    "Phone access" -> Icons.Rounded.PhoneAndroid
    AGENT_PHONE_ROUTE -> Icons.Rounded.MobileFriendly
    "App updates" -> Icons.Rounded.SystemUpdate
    "Terminal" -> Icons.Rounded.Terminal
    "System" -> Icons.Rounded.MonitorHeart
    "Logs" -> Icons.AutoMirrored.Rounded.Notes
    "Session checkpoints" -> Icons.Rounded.Restore
    "Profiles" -> ProfilesIcon
    "Providers & models" -> Icons.Rounded.Tune
    "Tools & commands" -> Icons.Rounded.Build
    "MCP servers" -> Icons.Rounded.Hub
    "About & licenses", "Licenses" -> Icons.Rounded.Info
    "Connection" -> Icons.Rounded.Link
    "Devices" -> Icons.Rounded.PhoneAndroid
    "Skills" -> SkillsIcon
    "Memory" -> MemoryIcon
    "Approvals" -> Icons.Rounded.FrontHand
    "Who can message" -> Icons.Rounded.GroupAdd
    "Learning" -> Icons.Rounded.Lightbulb
    "Usage" -> Icons.Rounded.BarChart
    "Projects" -> Icons.Rounded.Workspaces
    else -> Icons.Rounded.FolderOpen
}

/** Touch floor of every Settings row; UI tests assert against this same value. Idea 77: the kit's 64 dp two-line row, not the hub's own 78. */
internal val SettingsRowMinHeight = SettingsKit.RowMinHeightTwoLine

/** The overview's row summaries: fixed words through [uiText], user data (profile, version, language name) verbatim. */
@Composable internal fun localizedSettingsSummaries(snapshot: SettingsSnapshot): Map<String, SettingsRowSummary> =
    settingsSearchRoutes.associateWith { route -> settingsRowSummary(settingsSummary(route, snapshot)) { uiText(it) } }

/** The shared key of the hub card and page header pair; the narrow Settings scene morphs one into the other. */
internal fun settingsHeaderSharedKey(route: String): String = "settings-header:$route"
internal val LocalSettingsHubRowShare = androidx.compose.runtime.compositionLocalOf<((String) -> Any?)?> { null }
internal val LocalSettingsHeaderShare = androidx.compose.runtime.compositionLocalOf<Any?> { null }
@Composable private fun Modifier.settingsHubShared(route: String): Modifier {
    val share = LocalSettingsHubRowShare.current ?: return this
    val key = share(route) ?: return this
    return beaconShared(key)
}
/** [summary] is the row's current value and state pill, already localized; a row with neither keeps its static description. */
@Composable private fun SettingsRow(name: String, summary: SettingsRowSummary, compatibilityTag: String? = null, selected: Boolean? = null, visual: (@Composable RowScope.() -> Unit)? = null, onClick: () -> Unit) {
    val pill = summary.status != null && summary.statusLabel.isNotBlank()
    SettingsNavRow(
        label = uiText(settingsLabel(name)).named(), onClick = onClick, icon = settingsIcon(name),
        modifier = if (name in settingsHubRoutes) Modifier.settingsHubShared(settingsRoute(name)) else Modifier,
        value = summary.value.ifBlank { if (pill) "" else uiText(settingsDescriptions[name].orEmpty()) },
        status = summary.status.takeIf { pill }, statusLabel = summary.statusLabel,
        selected = selected, minHeight = SettingsRowMinHeight, valueMaxLines = if (name == "Profiles" && summary.value.isNotBlank()) 1 else 2,
        trailing = visual,
        testTag = compatibilityTag ?: "settings-row:$name",
    )
}
/** Tags older tests and saved routes rely on for renamed hub rows. */
private fun hubCompatibilityTag(name: String): String? = when (name) {
    "Connection" -> "settings-connection"
    "Chat" -> "settings-row:Settings"
    "Voice & calls" -> "settings-row:Beacon"
    "Notifications & Keep connected" -> "settings-row:Notifications"
    else -> null
}
@Composable private fun SettingsRows(names: List<String>, summaries: Map<String, SettingsRowSummary>, selectedPage: String?, onOpen: (String) -> Unit, tagged: Boolean = true, visuals: Map<String, @Composable RowScope.() -> Unit> = emptyMap()) {
    names.forEachIndexed { index, name ->
        if (index > 0) SettingsDivider()
        SettingsRow(name, summaries[name] ?: SettingsRowSummary(), if (tagged) hubCompatibilityTag(name) else null, selected = selectedPage?.let { settingsRoute(name) == it }, visual = visuals[name]) { onOpen(settingsRoute(name)) }
    }
}
@Composable private fun SettingsGroup(title: String, names: List<String>, summaries: Map<String, SettingsRowSummary>, modifier: Modifier = Modifier, selectedPage: String? = null, onOpen: (String) -> Unit, visuals: Map<String, @Composable RowScope.() -> Unit> = emptyMap()) {
    SettingsSection(if (title.isBlank()) "" else uiText(title), modifier, testTag = "settings-group:$title") { SettingsRows(names, summaries, selectedPage, onOpen, visuals = visuals) }
}

@Composable private fun SettingsAdvancedGroup(
    title: String, names: List<String>, expanded: Boolean, onToggle: () -> Unit,
    summaries: Map<String, SettingsRowSummary>, selectedPage: String?, onOpen: (String) -> Unit,
    visuals: Map<String, @Composable RowScope.() -> Unit>,
) {
    val clickLabel = uiText(if (expanded) "Collapse" else "Expand")
    val state = uiText(if (expanded) "Expanded" else "Collapsed")
    val value = if (expanded) "" else names.map { uiText(it) }.joinDots()
    SettingsSection(if (expanded) uiText(title) else "", testTag = "settings-group:$title") {
        SettingsNavRow(
            if (expanded) uiText("Hide") else uiText(title), onToggle,
            modifier = Modifier.semantics { stateDescription = state },
            icon = if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
            value = value, onClickLabel = clickLabel, testTag = "settings-server-toggle",
            trailing = visuals["Server"].takeIf { !expanded },
        )
        if (expanded) {
            SettingsDivider()
            SettingsRows(names, summaries, selectedPage, onOpen, visuals = visuals)
        }
    }
}
/** What the hub keeps while a page covers it: its place, its search and whether Server is open. */
internal class SettingsHubState(val advancedOpen: MutableState<Boolean>, val query: MutableState<String>, val list: LazyListState)
@Composable internal fun rememberSettingsHubState(): SettingsHubState {
    val open = rememberSaveable { mutableStateOf(false) }
    val query = rememberSaveable { mutableStateOf("") }
    val list = rememberLazyListState()
    return remember(open, query, list) { SettingsHubState(open, query, list) }
}

/** [shown] holds the localized label, description and keywords in [routes] order. */
internal fun matchingSettingsPages(routes: List<String>, shown: List<Triple<String, String, String>>, query: String,
    summaries: Map<String, SettingsRowSummary> = emptyMap()): List<SettingsSearchPage> {
    if (query.isBlank() || shown.size != routes.size) return emptyList()
    return routes.mapIndexedNotNull { index, route ->
        val (label, description, keywords) = shown[index]
        if (settingsRowMatches(route, label, description, keywords, query) || summaries[route]?.let { summary ->
                settingsValueMatches("${settingsLabel(route)} $label $description $keywords", summary.value, summary.statusLabel, query)
            } == true) SettingsSearchPage(route, label, description) else null
    }
}

/**
 * Stateless Settings overview: current values at a glance, one tap to the focused page. [onOpen] receives the exact
 * `BeaconViewModel.more` argument, [summaries] maps a row name to its localized value and pill (absent = the row's description).
 */
@Composable internal fun SettingsOverview(summaries: Map<String, SettingsRowSummary>, onOpen: (String) -> Unit, selectedPage: String? = null,
    /** 386: each row's own small live state, built by the caller from the data the hub already holds; absent = a plain row. */
    visuals: Map<String, @Composable RowScope.() -> Unit> = emptyMap(), model: String = "",
    entries: List<SettingsSearchEntry> = emptyList(), toggles: List<SettingsSearchToggle> = emptyList(), onToggle: (String, Boolean) -> Unit = { _, _ -> }, onAsk: ((String) -> Unit)? = null,
    onOpenRow: (String, String?) -> Unit = { route, _ -> onOpen(route) },
    profile: String = "", home: (@Composable () -> Unit)? = null,
    /** Hoisted by Settings, so Back finds the hub as it was left; standalone callers keep their own state. */
    hub: SettingsHubState = rememberSettingsHubState()) {
    var query by hub.query
    var advancedOpen by hub.advancedOpen
    // Only a search needs the matches, and they are worked out once per query and language, not on every recomposition of the overview.
    val text = uiTextLookup()
    val assistant = LocalAssistantName.current
    val shown = remember(query.isBlank(), text, assistant) { if (query.isBlank()) emptyList() else shownSettingsPages(text, assistant) }
    val shownPages = remember(query, shown, summaries) { matchingSettingsPages(settingsSearchRoutes, shown, query, summaries) }
    val shownEntries = remember(query.isBlank(), entries, text, assistant) { if (query.isBlank()) emptyList() else shownSettingsEntries(entries, text, assistant) }
    val foundEntries = remember(query, shownEntries) { settingsMatchingEntries(shownEntries, query) }
    val shownToggles = if (query.isBlank()) emptyList() else toggles.map { it to uiText(it.label) }
    val foundToggles = remember(query, shownToggles) { shownToggles.filter { (toggle, label) -> settingsValueMatches(toggle.label, label, "", query) } }
    val hits = remember(query, shownPages, foundEntries, foundToggles) {
        settingsHits(shownPages, settingsEntriesWithoutToggleDuplicates(foundEntries, foundToggles.map { it.second }), query)
    }
    SettingsList(testTag = "settings-overview", state = hub.list) {
        item { SettingsSearchField(query, { query = it }, uiText("Search settings"), testTag = "settings-search") }
        if (query.isNotBlank()) {
            item {
                SettingsSection(testTag = "settings-results") {
                    if (hits.isEmpty() && foundToggles.isEmpty()) SettingsEmpty(uiText("No matching settings"), Icons.Rounded.SearchOff, action = SettingsAction(uiText("Clear search"), { query = "" }))
                    else {
                        foundToggles.forEach { (toggle, label) -> SettingsSwitchRow(label, toggle.checked, { onToggle(toggle.key, if (toggle.inverted) !it else it) }, testTag = "settings-result:${toggle.key}") }
                        hits.forEachIndexed { index, hit ->
                            if (index > 0 || foundToggles.isNotEmpty()) SettingsDivider()
                            val route = hit.route
                            if (hit.entry) SettingsNavRow(hit.label, { onOpenRow(route, hit.label) }, value = hit.description)
                            else {
                                SettingsRow(route, summaries[route] ?: SettingsRowSummary(), compatibilityTag = null,
                                    selected = selectedPage?.let { settingsRoute(route) == it }, visual = visuals[route]) { onOpenRow(settingsRoute(route), hit.lookedFor) }
                            }
                        }
                    }
                    if (onAsk != null) SettingsNavRow(assistantText("Ask Beacon"), { onAsk(query) }, testTag = "settings-ask-beacon")
                }
            }
        } else {
            item { SettingsStatusCard(summaries, profile, model) { onOpen(settingsRoute(it)) } }
            if (home != null) item(key = "settings-home-insights") { home() }
            // One item: every hub row stays composed, so scroll-to and screen readers reach all of them.
            item { Column(verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap)) { settingsHubSections.forEach { (title, names) ->
                if (title == "Server") SettingsAdvancedGroup(title, names, advancedOpen, { advancedOpen = !advancedOpen }, summaries, selectedPage, onOpen, visuals)
                else SettingsGroup(title, names, summaries, selectedPage = selectedPage, onOpen = onOpen, visuals = visuals)
            } } }
        }
    }
}

/**
 * Overlays the chat record the ViewModel actually holds. A record that is absent, failed (`_error`) or still loading
 * (`_loading`) contributes nothing, and a key the record lacks stays unknown: no default is ever substituted, so the row
 * keeps its static description instead. Voice selection and key state come from phone storage, never the server record.
 */
internal fun SettingsSnapshot.withLoaded(chat: JSONObject?): SettingsSnapshot {
    fun JSONObject?.usable() = this?.takeIf { it.string("_error").isBlank() && !it.optBoolean("_loading") }
    val preferences = chat.usable()
    return copy(
        sendKey = preferences?.string("send_key").orEmpty(),
        formatMessages = preferences?.opt("render_user_markdown") as? Boolean,
        showThinking = preferences?.opt("show_thinking") as? Boolean,
        autoFollow = preferences?.opt("auto_scroll_follow") as? Boolean,
        animateBackground = preferences?.opt("animate_background") as? Boolean,
    )
}

/** A cached list record that is loaded and not failed; anything else is unknown, never an empty count. */
private fun JSONObject?.loadedRecord() = this?.takeIf { recordError(it).isBlank() && !it.optBoolean("_loading") }

/** The one pending plugin step the hub's App updates row points at, or blank when the plugin needs nothing. */
internal fun pluginActionWord(plugin: PluginRow): String = when {
    !plugin.actionable -> ""
    plugin.status in setOf(PluginStatus.Restart, PluginStatus.Waiting, PluginStatus.RestartFailed) -> "Restart Hermes"
    plugin.status == PluginStatus.DashboardFailed -> "Restart dashboard"
    else -> "Update Beacon on Hermes"
}

/** Reads the same local state as the focused pages, so a summary never claims more than the page it opens will show. */
@Composable private fun SettingsHome(vm: BeaconViewModel, selectedPage: String?, hub: SettingsHubState) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val prefs by vm.preferences.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val update by vm.app.updates.state.collectAsStateWithLifecycle()
    val skills by vm.phoneSettings.skills.collectAsStateWithLifecycle()
    val server by vm.phoneSettings.server.collectAsStateWithLifecycle()
    val profileCatalog = data["navigation-profiles"]
    val profileRows = profileCatalog?.rows("profiles").orEmpty()
    val profileLoading = ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading"))
    val modelId = if (profileLoading) "" else profileRows.firstOrNull { it.string("name") == ui.profile }?.string("model").orEmpty()
    // Named as the message box names it.
    val modelName = remember(modelId, data["picker:models"]) { chipModelName(chatModelTitle(modelId, data["picker:models"].loadedRecord()?.rows("groups").orEmpty())) }
    // M3: while a profile page is open here, the three rows that page shares with the profile's own settings open for the signed-in
    // profile, which is what tapping them did before these pages followed a profile at all.
    val editedProfile by vm.settingsProfile.collectAsStateWithLifecycle()
    val profileOpen = editedProfile.isNotBlank() && editedProfile != ui.profile
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected) { if (ui.connected) { vm.ensureLoaded("navigation-profiles", "/api/profiles"); vm.ensureLoaded("voice-settings", "/api/plugins/beacon/mobile/voice-settings") } }
    val context = LocalContext.current.applicationContext
    var keepConnectedEnabled by remember(context) { mutableStateOf(KeepConnectedService.isEnabled(context)) }
    DisposableEffect(context) {
        val preferences = context.getSharedPreferences(KeepConnectedService.PREFS, android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KeepConnectedService.KEY_ENABLED) keepConnectedEnabled = KeepConnectedService.isEnabled(context)
        }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    var voicePreferencesVersion by remember(context) { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val preferences = context.getSharedPreferences(VoiceKeyStore.PREFS, android.content.Context.MODE_PRIVATE)
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> voicePreferencesVersion++ }
        preferences.registerOnSharedPreferenceChangeListener(listener)
        onDispose { preferences.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val voiceSettings = data["voice-settings"]
    // Known on the first frame, so "Add key" never arrives late and pushes the rows below it down.
    val noted = remember(context, ui.profile) { runCatching { VoiceKeyStore(context).run { settings(ui.profile).provider.let { it to keyNoted(ui.profile, it) } } }.getOrNull() }
    val phoneVoice by produceState<Pair<String, Boolean>?>(noted, context, ui.profile, voicePreferencesVersion, voiceSettings) {
        value = withContext(Dispatchers.IO) { phoneVoiceKey(context, ui.profile, voiceSettings) }
    }
    // 372: the two rows count what Hermes holds, from the same read their pages show.
    val pendingRecord = data["native-pending:${ui.profile}"]
    LaunchedEffect(ui.origin, ui.owner, ui.connected, ui.profile) { if (ui.connected) vm.ensureLoaded("native-pending:${ui.profile}", PENDING_CHANGES_PATH, mapOf("profile" to ui.profile)) }
    // A read that failed is unknown, not empty: the row shows no count rather than claiming nothing waits.
    val waiting = remember(pendingRecord) { pendingRecord?.takeIf { recordError(it).isBlank() }?.let(::waitingCounts) }
    // "Who can message": the hub counts Hermes' pending direct-message pairing requests, from the same store its page uses.
    val pairingRecord = data[HERMES_PAIRING_CACHE_KEY]
    val pairingSaved = remember(pairingRecord, ui.profile) { pairingRecord?.let { cachedHermesPairing(ui.profile, it) } }
    var pairingPending by remember(ui.origin, ui.owner, ui.profile) { mutableStateOf(pairingSaved?.pending?.size) }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected, vm.client) {
        val active = vm.client
        if (active == null) { pairingPending = pairingSaved?.pending?.size ?: pairingPending; return@LaunchedEffect }
        val store = HermesPairingStore(active, vm.screens)
        pairingPending = try { store.refresh().pending.size } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            runCatching { store.cached() }.getOrNull()?.pending?.size ?: pairingPending
        }
    }
    LaunchedEffect(vm.client, ui.profile) {
        val active = vm.client ?: return@LaunchedEffect
        HermesPairingEvents.changed.collect { changed ->
            if (changed.sameAccount(active.scope) && changed.profile == active.scope.profile) {
                try { pairingPending = HermesPairingStore(active, vm.screens).refresh().pending.size }
                catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e }
            }
        }
    }
    val tools = data["native-tools"].loadedRecord()?.rows("items")
    val mcp = data["native-mcp"].loadedRecord()?.rows("servers")
    val checkpointSize = if (server.checkpointBytes > 0) Formatter.formatShortFileSize(context, server.checkpointBytes) else ""
    // Read again whenever Phone access changes a choice (also on a wide screen, where its page stays beside this list) and when the page changes.
    val phoneChanges by phoneAccessChanged.collectAsStateWithLifecycle()
    val phoneAccess = remember(context, ui.morePage, phoneChanges) { phoneAccessOn(context) }
    // While the offline bar stands, the last request that worked is no "Connected".
    val snapshot = settingsStates(ui.copy(connected = ui.connected && !LocalOfflineBannerShown.current), data, update, server, prefs.assistantProfile, phoneVoice, keepConnectedEnabled, phoneAccess, waiting, pairingPending).copy(
        profile = if (profileLoading) "" else profileNamer(vm, profileRows)(ui.profile),
        hardwareKeyboard = androidx.compose.ui.platform.LocalConfiguration.current.keyboard == android.content.res.Configuration.KEYBOARD_QWERTY,
        theme = prefs.theme, colorStyle = prefs.skin,
        assistantName = prefs.assistantName, assistantProfile = profileDisplayLabel(prefs.assistantProfile, profileRows, profileLoading),
        account = ui.owner,
        profileCount = profileRows.size.takeIf { !profileLoading && profileRows.isNotEmpty() },
        skillsOn = skills.skills.takeIf { it.isNotEmpty() && skills.profile == ui.profile }?.count(::skillOn),
        toolsOn = tools?.count { it.optBoolean("enabled") }, mcpServers = mcp?.size,
        checkpointSize = checkpointSize,
    ).withLoaded(data["profile-settings"])
    val chatPreferences = data["profile-settings"].loadedRecord()
    val summaries = localizedSettingsSummaries(snapshot).let { if (modelName.isBlank()) it else it + ("Profiles" to SettingsRowSummary(modelName)) }
    // 386: one small live state per hub row, each from the data this screen already holds. A row whose data is unknown draws nothing.
    val clock = System.currentTimeMillis()
    val staleBeat = serverBeatStale(server)
    val visuals = hubRowVisuals(
        skillsOn = snapshot.skillsOn,
        // 375/386: the dot means "new", so it follows the marks the page has not spent yet, and anything waiting on you.
        learned = unseenLearned(justLearnedSkills(skills.skills, clock), skills.seen).isNotEmpty() || (snapshot.waitingSkills ?: 0) > 0,
        serverInk = knownServerHealth(server.overall, staleBeat),
        diskCritical = serverPressureLines(server).any { it.disk && it.status == SettingsStatus.Error },
        updateReady = snapshot.updateReady,
    )
    val hermesSettings = vm.cachedHermesSettings(ui.profile)
    val entries = remember(skills, data, ui.profile, hermesSettings) {
        profileSettingSearchEntries(hermesSettings ?: JSONObject()) + generalSettingsSearchEntries(vm.app.firebaseConfigured) + settingsSearchEntries(skills.skills.takeIf { skills.profile == ui.profile }.orEmpty(),
            data["picker:models"].loadedRecord()?.rows("groups").orEmpty(), data["slash:catalog"].loadedRecord()?.rows("commands").orEmpty())
    }
    LaunchedEffect(ui.connected, ui.profile) { if (ui.connected) { vm.phoneSettings.loadSkills(false); vm.loadSlashCatalog(); vm.ensureLoaded("picker:models", "/api/models") } }
    val keepConnectedAction = rememberKeepConnectedSearchAction(vm)
    val phoneToggles = listOf(SettingsSearchToggle(SettingsSearchToggleLabels.ShowMessageText, "alert_message_text", prefs.alertMessageText), SettingsSearchToggle(SettingsSearchToggleLabels.SendAppLogs, "send_app_logs", prefs.sendAppLogs)) +
        if ((vm.client?.scope ?: vm.restoredScope()) != null) listOf(SettingsSearchToggle(SettingsSearchToggleLabels.KeepConnected, "keep_connected", keepConnectedEnabled)) else emptyList()
    SettingsOverview(summaries, { route ->
        if (route.startsWith(SETTINGS_SKILL_SEARCH_PREFIX)) {
            val name = route.removePrefix(SETTINGS_SKILL_SEARCH_PREFIX)
            skills.skills.firstOrNull { it.name == name }?.let(vm.phoneSettings::openSkill)
            vm.more("Skills")
        } else if (route in settingsProfilePages && profileOpen) vm.openSettingsProfileTool(ui.profile, route)
        else vm.more(route)
    }, selectedPage, visuals, modelName, entries, chatPreferences?.let(::settingsToggles).orEmpty() + phoneToggles,
        onToggle = { key, value -> when (key) {
            "alert_message_text" -> vm.setAlertMessageText(value)
            "send_app_logs" -> vm.setSendAppLogs(value)
            "keep_connected" -> keepConnectedAction(value)
            else -> vm.nativePreferences(json(key to value))
        } }, onAsk = { query ->
            val setting = askBeaconSetting(query, (vm.client?.scope ?: vm.restoredScope()) != null)
            if (setting != null) {
                vm.nativePreferences(json(setting.first to setting.second))
                if (setting.first == "show_thinking") vm.more("Settings")
            } else vm.askBeacon(query, askBeaconStatus(snapshot))
        }, onOpenRow = { route, lookedFor -> vm.more(route, lookedFor) }, profile = snapshot.profile, home = { HermesHomeInsights(vm) }, hub = hub)
}

/**
 * 386: the hub's one small live state per row, from that row's own data alone. Every value is nullable on purpose: an
 * unread skill count or a document with room left draws nothing rather than a placeholder.
 * The Memory ring is not here: the hub has no Memory row, so the ring wears the profile page's Memory row, the one Settings
 * path into it (NativeBotSettings `profile-memory`).
 */
@Composable internal fun hubRowVisuals(skillsOn: Int?, learned: Boolean, serverInk: SettingsStatus?, updateReady: Boolean, diskCritical: Boolean = false): Map<String, @Composable RowScope.() -> Unit> = mapOf(
    // The row's own value already says how many are on, so the trailing mark is only the news: a dot when something is new.
    "Skills" to { if (learned && skillsOn != null) HubDot(MaterialTheme.colorScheme.primary, "settings-row-skills-dot") },
    // The System row uses the server health verdict, and a nearly full disk outranks it.
    "System" to { if (diskCritical) DiskDot() else if (serverInk != null) HubDot(serverInk) },
    // The folded Server group hides that row, so it carries the disk's dot itself.
    "Server" to { if (diskCritical) DiskDot() },
    "App updates" to { if (updateReady) Icon(Icons.Rounded.ArrowCircleUp, null, Modifier.size(20.dp).testTag("settings-row-update-ready"), tint = MaterialTheme.colorScheme.primary) },
)

/** 386: the hub's marks are small on purpose: a state, not a second label. */
@Composable private fun HubDot(ink: Color, tag: String, modifier: Modifier = Modifier) {
    Box(modifier.size(6.dp).clip(CircleShape).background(ink).testTag(tag))
}
/** The dot says what it is about, since nothing beside it does. */
@Composable private fun DiskDot() {
    val words = joinDots(uiText("Disk"), uiText("Very low"))
    HubDot(rememberSettingsStatusPalette().ink(SettingsStatus.Error), "settings-row-disk-dot", Modifier.semantics { contentDescription = words })
}
@Composable private fun HubDot(ink: SettingsStatus) = HubDot(rememberSettingsStatusPalette().ink(ink), "settings-row-server-dot")

/** The Settings scene state: the page route plus the inner panel of the pages that open one (voice setup, bot profile, skill, memory editor). */
internal data class SettingsScene(val page: String, val panel: Any? = null)

/** Deeper pages arrive forward; Back plays the same wipe from the start edge. */
internal fun settingsSceneDirection(initial: SettingsScene, target: SettingsScene): Int =
    if (settingsPageDepth(target.page, target.panel) < settingsPageDepth(initial.page, initial.panel)) -1 else 1

@Composable fun MoreScreen(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val restoringProfile by vm.settingsProfileRestoring.collectAsStateWithLifecycle()
    val voicePage by vm.voicePage.collectAsStateWithLifecycle()
    LaunchedEffect(vm, restoringProfile, ui.connected, ui.owner, ui.profile, ui.morePage, vm.client) { if (ui.connected && restoringProfile) vm.restoreSettingsProfile() }
    val page = normalizeSettingsPage(ui.morePage)
    // A retired category draws the hub. Clear the saved route too so system Back treats it as the hub.
    LaunchedEffect(ui.morePage) {
        val current = vm.ui.value
        if (ui.morePage.isNotBlank() && page.isBlank() && current.tab == "More" && current.morePage == ui.morePage) vm.tab("More")
    }
    // Kept for the whole Settings visit, so Back from a page finds the hub as it was left.
    val hub = rememberSettingsHubState()
    val pageStates = rememberSaveableStateHolder()
    var previousPage by remember { mutableStateOf(page) }
    LaunchedEffect(page) {
        val old = previousPage
        if (old != page) {
            if (old.isNotBlank() && !vm.settingsHistoryHas("More", old)) pageStates.removeState("settings:$old")
            previousPage = page
        }
    }
    // These destinations navigate within one saved route. Only a change of panel starts another entry.
    val panel: Any? = when (page) {
        "Beacon" -> voicePage.takeUnless { it == "home" }
        "Profiles" -> {
            val bots = vm.phoneSettings.bots.collectAsStateWithLifecycle()
            remember(bots) { derivedStateOf(structuralEqualityPolicy()) { bots.value.let { if (it.selected == null && !it.editing) null else it.selected?.profile to it.editing } } }.value
        }
        "Skills" -> {
            val skills = vm.phoneSettings.skills.collectAsStateWithLifecycle()
            remember(skills) { derivedStateOf(structuralEqualityPolicy()) { skills.value.let { if (it.selected == null && !it.editing) null else it.selected?.name to it.editing } } }.value
        }
        "Memory" -> {
            val memory = vm.phoneSettings.memory.collectAsStateWithLifecycle()
            remember(memory) { derivedStateOf(structuralEqualityPolicy()) { memory.value.editing.takeIf(String::isNotBlank) } }.value
        }
        else -> null
    }
    val scene = SettingsScene(page, panel)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val depth = settingsPageDepth(page, panel)
    val target = if (panel == null) page else page to panel
    val priorDepth = remember { intArrayOf(depth) }
    // The direction is fixed for the target so a mid-entry recomposition cannot flip the page to the other edge.
    val from = remember(target, rtl) { pageEntryDirection(depth >= priorDepth[0], rtl).also { priorDepth[0] = depth } }
    val settingsBack = page.isNotBlank() && page !in setOf("Skills", "Memory", "Bots", "Profiles") &&
        page != PROFILE_HERMES_MORE_ROUTE && profileSettingId(page) == null && !(page == dev.hermes.android.voiceKeySetupPage() && voicePage != "home")
    val backState = rememberPredictiveBackState(settingsBack, vm::backFromSettings)
    val pageMotion = Modifier.predictiveBackTransform(backState).then(Modifier.contentEntry(target, from = from, flipForRtl = false))
    val pluginStatus = ui.bootstrap.optJSONObject("optional_features")?.optString("plugin").orEmpty()
    CompositionLocalProvider(LocalPredictiveBack provides backState) {
        val wide = settingsUsesWideSplit(currentWindowWidthDp(), page)
        Row(Modifier.fillMaxSize()) {
            if (wide) {
                Column(Modifier.width(PANE_MIN_WIDTH_DP.dp).fillMaxHeight().testTag("settings-wide-list")) {
                    Header(uiText("Settings"), menu = LocalOpenNavigationMenu.current, glyphDestination = "Settings")
                    Box(Modifier.weight(1f).fillMaxWidth()) { SettingsHome(vm, settingsBasePage(page), hub) }
                }
                VerticalDivider()
            }
            Box(Modifier.weight(1f).fillMaxHeight().then(pageMotion)) {
                BeaconSceneSwitch(scene, Modifier.fillMaxSize(), label = "settings-scene", contentKey = { it.page }, direction = ::settingsSceneDirection, immediate = true) { shown ->
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
                        val size = if (settingsFullWidthPage(shown.page)) Modifier else Modifier.widthIn(max = 640.dp)
                        Box(size.fillMaxSize().then(if (wide) Modifier.testTag("settings-wide-detail") else Modifier)) {
                            if (shown.page.isNotBlank()) {
                                CompositionLocalProvider(LocalSettingsHeaderShare provides settingsHeaderSharedKey(shown.page).takeUnless { wide }) {
                                    pageStates.SaveableStateProvider("settings:${shown.page}") {
                                        SettingsLookupHost(vm.settingsLookedFor, vm::clearSettingsLookedFor) {
                                            MoreSettingsRoute(vm, ui, shown.page, pluginStatus)
                                        }
                                    }
                                }
                            } else if (wide) Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                EmptyState(uiText("Choose a setting"), "", Icons.Rounded.Tune, centered = true)
                            } else CompositionLocalProvider(LocalSettingsHubRowShare provides (::settingsHeaderSharedKey).takeUnless { backState.carriedAway }) {
                                Column(Modifier.fillMaxSize()) {
                                    Header(uiText("Settings"), back = null, menu = LocalOpenNavigationMenu.current, glyphDestination = "Settings")
                                    SettingsHome(vm, null, hub)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    NativeCatalog(vm)
}

/** A route's header with the body below it, for the states that replace a page (missing plugin, reconnect, restoring). */
@Composable private fun SettingsStatePage(vm: BeaconViewModel, page: String, back: Boolean = true, refreshing: Boolean = false, content: LazyListScope.() -> Unit) {
    // These pages own Back while their real content is shown; a state page replaces that content, so it keeps Back working.
    val profileRoute = page == PROFILE_HERMES_MORE_ROUTE || profileSettingId(page) != null
    if (page in setOf("Skills", "Memory", "Bots", "Profiles") || profileRoute) rememberPredictiveBackState(true, vm::backFromSettings)
    val title = when {
        page == PROFILE_HERMES_MORE_ROUTE -> "More"
        profileRoute -> "Profile settings"
        else -> settingsLabel(page)
    }
    Column(Modifier.fillMaxSize()) {
        Header(uiText(title).named(), back = if (back) ({ vm.backFromSettings() }) else null, menu = LocalOpenNavigationMenu.current, titleMaxLines = 2)
        SettingsList(Modifier.weight(1f), refreshing = refreshing, content = content)
    }
}

@Composable private fun MoreSettingsRoute(vm: BeaconViewModel, ui: AppState, page: String, pluginStatus: String) {
    if (settingsNeedsBeaconPlugin(page, pluginStatus)) {
        SettingsStatePage(vm, page) { item { SettingsSection(testTag = "settings-plugin-missing") { MissingBeaconPluginState(compact = true) } } }
        return
    }
    // Only the pages Hermes alone answers fall back to Reconnect; this phone's own pages (Connection, Appearance, Privacy…) open offline.
    val remotePage = settingsBasePage(page) in settingsRemoteRoutes
    val savedData by vm.data.collectAsStateWithLifecycle()
    val chat = vm.pickerChat()
    val savedUsage = page == "Session usage" && chat.sessionId.isNotBlank() && savedData["native-usage:${ui.profile}:${chat.sessionId}"] != null
    val prefs by vm.preferences.collectAsStateWithLifecycle()
    val savedPhone = page == AGENT_PHONE_ROUTE && savedData[agentPhoneCacheKey(prefs.assistantProfile)] != null
    if (remotePage && page != "Files" && vm.client == null && !ui.loading && !savedUsage && !savedPhone && !savedPageHasCopy(page, savedData)) {
        SettingsStatePage(vm, page, back = page !in setOf("Skills", "Bots")) {
            item {
                SettingsStatusHero(SettingsStatus.Error, uiText("Reconnect to Hermes"), line = uiText("Check your network"),
                    primary = SettingsAction(uiText("Reconnect"), { vm.connect(ui.origin) }, testTag = "settings-reconnect"))
            }
        }
        return
    }
    val restoringProfile by vm.settingsProfileRestoring.collectAsStateWithLifecycle()
    val restoreError by vm.settingsProfileRestoreError.collectAsStateWithLifecycle()
    // M2: the Tools, MCP and Providers pages are read for one profile too, so they wait here instead of drawing the signed-in
    // profile's answers and working switches while this profile's client is still being restored.
    if (restoringProfile && (page in setOf("Skills", "Memory", "Vault", "Profiles") || page == PROFILE_HERMES_MORE_ROUTE || profileSettingId(page) != null ||
            settingsBasePage(page) in settingsProfilePages)) {
        SettingsStatePage(vm, page, refreshing = restoreError.isBlank()) {
            item {
                SettingsSection(uiText("Profile settings"), testTag = "settings-restoring") {
                    if (restoreError.isBlank()) SettingsSkeletonRows(2)
                    else SettingsErrorRow(uiText(restoreError), vm::restoreSettingsProfile, uiText("Retry"), retryTestTag = "settings-restore-retry")
                }
            }
        }
        return
    }
    val settingId = profileSettingId(page)
    if (settingId == "open-tools" || settingId == "open-mcp") {
        ProfileSettingRedirect(vm, ui.profile, if (settingId == "open-tools") "Tools & commands" else "MCP servers")
        return
    }
    when {
        page in setOf("Skills", "Memory") -> NativePhonePreferences(vm, page)
        page == "Vault" -> NativeVaultPage(vm)
        page == "Bots" -> NativeBotModeScreen(vm)
        page == "Profiles" -> NativeProfilesPage(vm)
        page == PROFILE_HERMES_MORE_ROUTE || settingId != null -> NativeProfilesPage(vm, page)
        page in setOf("System", "Logs", "Session checkpoints") -> NativeServerPage(vm, page)
        page == "Projects" -> NativeProjectsScreen(vm, onBack = { vm.backFromSettings() })
        page == "Files" -> SpacesScreen(vm, onBack = { vm.backFromSettings() })
        page == "Usage" -> HermesUsagePage(vm)
        page == "Learning" -> HermesLearningPage(vm)
        page == "Settings" -> NativeChatPreferences(vm)
        page == "Pairing" -> HermesPairingScreen(vm)
        page == "Phone access" -> PhoneAccessSettings(vm)
        page == "Terminal" -> HostTerminalPage(vm, ui)
        page == "Privacy" -> PrivacySettings(vm)
        page == AGENT_PHONE_ROUTE -> AgentPhoneSettings(vm)
        page == "Connection doctor" -> ConnectionDoctorPage(vm)
        page == "Connection" -> Column(Modifier.fillMaxSize()) {
            Header(uiText("Connection"), back = { vm.backFromSettings() }, menu = LocalOpenNavigationMenu.current, titleMaxLines = 2)
            ConnectionSettings(vm, pluginStatus == "absent")
        }
        page in setOf("Appearance", "Assistant", "Beacon", "Notifications", "App updates", "Licenses") -> Column(Modifier.fillMaxSize()) {
            // Fixed route names only reach this branch; Skills/Bots are handled above and keep their own headers.
            // The voice is the open profile's, also right after another profile's own settings.
            val voiceOf = if (page == "Beacon" && savedData["navigation-profiles"]?.rows("profiles").orEmpty().size > 1) profileLine(vm, ui.profile) else ""
            Header(uiText(settingsLabel(page)), voiceOf, back = { vm.backFromSettings() }, menu = LocalOpenNavigationMenu.current, titleMaxLines = 2)
            when (page) {
                "Beacon" -> BeaconSettings(vm, pluginStatus == "absent")
                "Assistant" -> AssistantSettings(vm)
                "Appearance" -> AppearanceSettings(vm)
                "Notifications" -> NotificationSettings(vm)
                "App updates" -> AppUpdates(vm)
                "Licenses" -> LicenseScreen(vm)
            }
        }
        settingsBasePage(page) != page -> AddProviderPage(vm, page)
        else -> NativeAdministration(vm, page)
    }
}

@Composable private fun ProfileSettingRedirect(vm: BeaconViewModel, profile: String, page: String) {
    LaunchedEffect(profile, page, vm.client) { if (profile.isNotBlank() && vm.client != null) vm.openSettingsProfileTool(profile, page) }
    Box(Modifier.fillMaxSize())
}

/** The option tags tests and saved layouts know: English label and stored value, whatever language or assistant name the row shows. */
private fun choiceTags(label: String, options: List<String>) = options.associateWith { "choice-option:$label:$it" }

@Composable private fun NativeChatPreferences(vm: BeaconViewModel) {
    val data by vm.data.collectAsStateWithLifecycle()
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    val busyOverride by vm.busySendOverride.collectAsStateWithLifecycle()
    val record = data["profile-settings"]
    val settings = record ?: LocalBeaconSettings.current
    val failed = recordError(record).isNotBlank()
    val busyOptions = listOf("steer", "queue")
    val keyOptions = listOf("enter", "ctrl_enter")
    Column(Modifier.fillMaxSize()) {
        Header(uiText(settingsLabel("Settings")), back = { vm.backFromSettings() }, menu = LocalOpenNavigationMenu.current, titleMaxLines = 2)
        SettingsList(refreshing = record?.optBoolean("_loading") == true, testTag = "chat-preferences") {
            if (failed) item { SettingsSection(testTag = "chat-preferences-error") { SettingsErrorRow(uiText("Couldn't load chat settings"), null, "") } }
            item {
                val hardwareKeyboard = androidx.compose.ui.platform.LocalConfiguration.current.keyboard == android.content.res.Configuration.KEYBOARD_QWERTY
                SettingsSection(uiText("When you send"), testTag = "settings-section:Sending") {
                    // The stored values stay steer and queue, and the option tags keep the old English label, so saved choices and tests still find them.
                    SettingsChoiceRow(
                        assistantText("If you send while Beacon replies"), busyOverride ?: preferences.busySendAction, busyOptions, { vm.setBusySendAction(it) },
                        icon = Icons.AutoMirrored.Rounded.CallSplit, optionLabels = mapOf("steer" to "Steer", "queue" to "Queue"),
                        optionIcons = mapOf("steer" to Icons.AutoMirrored.Rounded.CallSplit, "queue" to Icons.AutoMirrored.Rounded.PlaylistAdd),
                        optionTestTags = choiceTags("While Beacon is replying", busyOptions), enabled = preferences.busySendLoaded, style = ChoiceStyle.Segmented, fitSegments = true,
                    )
                    // A soft keyboard's Enter always adds a line (the composer sends only on a key event), so the row needs a keyboard.
                    if (hardwareKeyboard) {
                        SettingsDivider()
                        SettingsChoiceRow(
                            uiText("Enter key"), settings.string("send_key", "enter"), keyOptions, { vm.nativePreferences(json("send_key" to it)) },
                            icon = Icons.Rounded.Keyboard, optionLabels = mapOf("enter" to "Sends", "ctrl_enter" to "New line"),
                            optionTestTags = choiceTags("Send shortcut", keyOptions), enabled = !failed, style = ChoiceStyle.Segmented, fitSegments = true,
                            hint = if (settings.string("send_key", "enter") != "enter") uiText("Ctrl + Enter sends") else "",
                        )
                    }
                }
            }
            item {
                SettingsSection(uiText("Display")) {
                    SettingsSwitchRow(uiText("Format your messages"), settings.optBoolean("render_user_markdown", false), { vm.nativePreferences(json("render_user_markdown" to it)) }, icon = Icons.Rounded.TextFormat, enabled = !failed, testTag = "chat-pref-format")
                    SettingsDivider()
                    SettingsSwitchRow(uiText("Show thinking"), settings.optBoolean("show_thinking", true), { vm.nativePreferences(json("show_thinking" to it)) }, icon = Icons.Rounded.Psychology, enabled = !failed, testTag = "chat-pref-thinking")
                    SettingsDivider()
                    SettingsSwitchRow(uiText("Catch me up"), settings.optBoolean("catch_me_up", false), { vm.nativePreferences(json("catch_me_up" to it)) }, icon = Icons.AutoMirrored.Rounded.Notes, enabled = !failed, testTag = "chat-pref-catch-up")
                    SettingsDivider()
                    SettingsSwitchRow(uiText("Follow new replies"), settings.optBoolean("auto_scroll_follow", true), { vm.nativePreferences(json("auto_scroll_follow" to it)) }, icon = Icons.Rounded.VerticalAlignBottom, enabled = !failed, testTag = "chat-pref-follow")
                    SettingsDivider()
                    // "Calm motion" (idea 320): the switch now says what the phone should do, so its on state is the calm choice.
                    // The stored "animate_background" keeps its meaning for the screens that already read it, inverted here.
                    SettingsSwitchRow(uiText("Calm motion"), !settings.optBoolean("animate_background", true), { vm.nativePreferences(json("animate_background" to !it)) }, icon = Icons.Rounded.AutoAwesome, enabled = !failed, testTag = "chat-pref-animation")
                }
            }
        }
    }
}

@Composable fun StructuredRead(value: JSONObject, depth: Int = 0) {
    val keys = remember(value) { value.keys().asSequence().filter { !it.startsWith('_') && !privateStructuredKey(it) }.toList() }
    var visible by remember(value) { mutableIntStateOf(24) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        keys.take(visible).forEach { key ->
            val item = value.opt(key)
            if (item != JSONObject.NULL && item != null && (item is JSONObject || item is JSONArray || item.toString().isNotBlank())) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(key.replace('_', ' ').replaceFirstChar(Char::titlecase), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    StructuredReadValue(item, depth + 1)
                }
            }
        }
        if (visible < keys.size) TextButton(onClick = { visible += 24 }, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Show more")) }
    }
}
@Composable private fun StructuredReadValue(value: Any, depth: Int = 0) {
    when {
        depth > 8 -> Text("…", style = MaterialTheme.typography.bodySmall)
        value is JSONObject -> {
            var expanded by remember(value) { mutableStateOf(depth <= 1) }
            Column {
                TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText(if (expanded) "Hide details" else "Show details")) }
                if (expanded) Box(Modifier.padding(start = 12.dp)) { StructuredRead(value, depth) }
            }
        }
        value is JSONArray -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            var visible by remember(value) { mutableIntStateOf(24) }
            if (value.length() == 0) Text(uiText("No entries"), style = MaterialTheme.typography.bodySmall)
            (0 until minOf(value.length(), visible)).forEach { index -> StructuredReadValue(value.opt(index) ?: "", depth + 1) }
            if (visible < value.length()) TextButton(onClick = { visible += 24 }, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Show more")) }
        }
        else -> SelectionContainer { Text(value.toString(), style = MaterialTheme.typography.bodyLarge) }
    }
}

/** Where the phone stands with Hermes. Signed out and checking get their own verdicts so "Offline" never blames the network for a missing sign-in. */
internal enum class ConnectionVerdict { Connected, Checking, SignedOut, Offline }
internal fun connectionVerdict(connected: Boolean, working: Boolean, authenticated: Boolean, hasAddress: Boolean): ConnectionVerdict = when {
    connected -> ConnectionVerdict.Connected
    working -> ConnectionVerdict.Checking
    hasAddress && !authenticated -> ConnectionVerdict.SignedOut
    else -> ConnectionVerdict.Offline
}
/** The address without its scheme or path, as people say it; a value that is not a URL is returned as typed. */
internal fun settingsHost(address: String): String {
    val trimmed = address.trim()
    return runCatching { java.net.URI(trimmed).authority }.getOrNull()?.takeIf(String::isNotBlank) ?: trimmed.removeSuffix("/")
}

/** 390: this phone, the line it measures, and Hermes. The line is sage under 300 ms, amber over 800 ms, and broken when nothing answers. */
@Composable internal fun ConnectionLinkRow(millis: Long?, broken: Boolean, host: String, modifier: Modifier = Modifier, checks: Int = 0) {
    // Three gold dots run the line once for each check; none when motion is off.
    val run = remember { Animatable(0f) }
    val motion = rememberNativeMotionEnabled()
    val gold = MaterialTheme.colorScheme.primary
    LaunchedEffect(checks, motion) {
        if (checks == 0 || !motion) return@LaunchedEffect
        run.snapTo(0f)
        run.animateTo(1f, tween(BeaconMotion.Moment, easing = LinearEasing))
    }
    val ink = rememberSettingsStatusPalette()
    val colour = when (connectionLinkInk(millis, broken)) {
        LinkInk.Fresh -> ink.ink(SettingsStatus.Ok)
        LinkInk.Slow -> ink.ink(SettingsStatus.Attention)
        LinkInk.Broken -> ink.ink(SettingsStatus.Error)
        LinkInk.Unknown -> MaterialTheme.colorScheme.outline
    }
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp).testTag("connection-link"), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        SettingsIconTile(Icons.Rounded.Smartphone)
        Box(Modifier.weight(1f).height(24.dp), contentAlignment = Alignment.Center) {
            // The line is drawn, not simulated: it is the one measurement this page took, or a break when there is none.
            Box(Modifier.fillMaxWidth().height(2.dp).background(colour))
            if (run.isRunning) Canvas(Modifier.fillMaxWidth().height(6.dp).testTag("connection-link-dots")) {
                // The last dot trails the first by two gaps, so the run lasts until it has left the line.
                repeat(3) { dot ->
                    val at = run.value * 1.24f - dot * .12f
                    if (at in 0f..1f) drawCircle(gold, 3.dp.toPx(), Offset(at * size.width, size.height / 2f))
                }
            }
            if (broken) Icon(Icons.Rounded.LinkOff, null, Modifier.size(18.dp).background(MaterialTheme.colorScheme.surface), tint = colour)
            else Text(if (millis == null) "" else "$millis ms", Modifier.background(MaterialTheme.colorScheme.surface).padding(horizontal = 6.dp),
                style = MaterialTheme.typography.labelMedium, color = colour, maxLines = 1)
        }
        SettingsIconTile(Icons.Rounded.Dns)
        Text(host, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    }
}

/**
 * 139: "Last 7 days: 3 drops, longest 4 min", then one row per drop with the network it happened on, so the page answers "is it
 * the app or Hermes?". A week with no drop says so in one row rather than showing an empty card.
 */
@Composable internal fun ConnectionDiaryRows(diary: ConnectionDiary, now: Long, modifier: Modifier = Modifier) {
    val plural = pluralTextLookup()
    val longest = agoSeconds(diary.longestMillis / 1_000L)
    val longestWords = uiText(agoFigure(longest)).replace("{0}", "${longest.count}")
    SettingsSection(uiText("Last 7 days"), modifier = modifier, testTag = "settings-connection-diary") {
        if (diary.empty) {
            SettingsValueRow(uiText("No drops"), icon = Icons.Rounded.Link, testTag = "connection-diary-none")
            return@SettingsSection
        }
        SettingsValueRow(plural("{n} drops", diary.count), icon = Icons.Rounded.Timeline,
            value = uiText("Longest {0}").replace("{0}", longestWords), testTag = "connection-diary-summary")
        diary.drops.take(7).forEachIndexed { index, drop ->
            SettingsDivider(start = 16.dp)
            val network = uiText(dropNetworkWords(drop.network))
            SettingsValueRow(if (drop.vpn) joinDots(network, uiText("VPN")) else network, value = agoText(now, drop.startedAt),
                testTag = "connection-diary-drop-$index")
        }
    }
}

/** Phones is the sixth item of the Connection page. */
private const val PHONES_ITEM = 5
@Composable private fun ConnectionSettings(vm: BeaconViewModel, pluginAbsent: Boolean) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val profileCatalog = data["navigation-profiles"]
    val profileRows = profileCatalog?.rows("profiles").orEmpty()
    val profileLoading = ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading"))
    val profileName = if (profileLoading) "" else profileNamer(vm, profileRows)(ui.profile)
    LaunchedEffect(ui.origin, ui.owner, ui.connected) { if (ui.connected) vm.ensureLoaded("navigation-profiles", "/api/profiles") }
    var origin by rememberSaveable(ui.origin) { mutableStateOf(ui.origin) }
    var editing by rememberSaveable(ui.origin) { mutableStateOf(false) }
    // An address that names no server stays in its field with the line that says so, as on the setup page.
    var addressRefused by rememberSaveable(ui.origin) { mutableStateOf("") }
    val signOutTitle = uiText("Sign out of Beacon")
    val signOutExplanation = uiText("Your drafts stay on this phone.")
    val signOutLabel = uiText("Sign out")
    // 278: the confirm's two choices. The erase asks once more, because it can't be undone; a plain sign-out never does.
    @Composable fun question() = key(android.os.Process.myPid(), ui.origin, ui.owner, ui.authenticated) {
        rememberSaveable { mutableStateOf(false) }
    }
    var signOutAsk by question()
    var eraseAsk by question()
    // What the account leaves on this phone goes first, and that can take seconds: the question stands until the sign-in page comes.
    val leavingErase by vm.logoutErasing.collectAsStateWithLifecycle()
    val leaving = leavingErase != null
    fun leave(erase: Boolean) {
        vm.logout(erase)
        signOutAsk = false
        eraseAsk = false
    }
    val host = settingsHost(ui.origin)
    val verdict = connectionVerdict(ui.connected && !LocalOfflineBannerShown.current, ui.loading || ui.restoringSession, ui.authenticated, ui.origin.isNotBlank())
    val status = when (verdict) {
        ConnectionVerdict.Connected -> SettingsStatus.Ok
        ConnectionVerdict.Checking -> SettingsStatus.Working
        ConnectionVerdict.SignedOut -> SettingsStatus.Attention
        ConnectionVerdict.Offline -> SettingsStatus.Error
    }
    val title = uiText(when (verdict) {
        ConnectionVerdict.Connected -> "Connected"
        ConnectionVerdict.Checking -> "Reconnecting..."
        ConnectionVerdict.SignedOut -> "Signed out"
        ConnectionVerdict.Offline -> "Can't reach Hermes"
    })
    val motion = rememberNativeMotionEnabled()
    // The quiet read on open times itself, so the figure is there without a tap (idea 390); a request that fails leaves the line broken.
    val admission = vm.connectionSignIn(ui)
    val figures = remember(vm, admission) { admission?.let(vm::connectionFiguresFor) }
    var checks by remember(admission) { mutableIntStateOf(0) }
    LaunchedEffect(admission, ui.connected) {
        val active = vm.client
        if (!ui.connected || active == null || figures == null || vm.connectionSignIn(vm.ui.value) !== admission) return@LaunchedEffect
        checks++
        val started = SystemClock.elapsedRealtime()
        val answered = try { active.nativeGet("/api/status"); true }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { false }
        if (vm.connectionSignIn(vm.ui.value) !== admission) return@LaunchedEffect
        figures.trip = if (answered) SystemClock.elapsedRealtime() - started else null
        figures.broken = !answered
    }
    // 264: Remove on "New phone added" lands on Phones; a lazy list composes that section, and its confirm, only once it is on screen.
    val list = rememberLazyListState()
    val phoneToRemove by vm.phoneToRemove.collectAsStateWithLifecycle()
    LaunchedEffect(phoneToRemove) { if (phoneToRemove != null) list.scrollToItem(PHONES_ITEM) }
    SettingsList(testTag = "settings-connection-page", state = list) {
        item {
            SettingsStatusHero(
                status, title, line = if (verdict == ConnectionVerdict.Offline) uiText("Check your network") else host, lineTestTag = "connection-host",
                // An address is read from both ends: one line, the middle cut, so the port always shows.
                lineMaxLines = 1, lineOverflow = TextOverflow.MiddleEllipsis,
                meta = if (ui.owner.isBlank() && profileName.isBlank()) null else ({
                    if (ui.owner.isNotBlank()) SettingsBadge(ui.owner, testTag = "connection-account")
                    if (profileName.isNotBlank()) SettingsBadge(profileName, testTag = "connection-profile")
                }),
                primary = if (verdict == ConnectionVerdict.Connected) null else SettingsAction(uiText("Reconnect"), { vm.connect(ui.origin) }, enabled = ui.origin.isNotBlank(), loading = verdict == ConnectionVerdict.Checking, testTag = "connection-reconnect"),
            )
        }
        item {
            SettingsSection(testTag = "settings-connection-link") {
                ConnectionLinkRow(figures?.trip, figures?.broken == true || verdict == ConnectionVerdict.Offline || verdict == ConnectionVerdict.SignedOut, host, checks = checks)
            }
        }
        // 139: the drops this phone already recorded, so "is it the app or Hermes?" has an answer on the page that asks it.
        item {
            // 139: the diary is a file read, so it waits for IO rather than the first frame (Should 12 of the S3 review).
            LaunchedEffect(admission) {
                if (figures == null) return@LaunchedEffect
                val loaded = withContext(Dispatchers.IO) {
                    val now = System.currentTimeMillis()
                    connectionDiary(vm.app.stalls.completedRows(ui.origin), now) to now
                }
                if (vm.connectionSignIn(vm.ui.value) === admission) figures.diary = loaded
            }
            figures?.diary?.let { (diary, now) -> ConnectionDiaryRows(diary, now) }
        }
        item {
            SettingsSection(uiText("Server"), testTag = "settings-section:Server") {
                Column(Modifier.animateContentSize(tween(if (motion) BeaconMotion.Standard else 0))) {
                    SettingsNavRow(uiText("Server address"), { editing = !editing }, icon = Icons.Rounded.Dns, value = host, valueTestTag = "connection-server-value", testTag = "connection-server-row", valueOverflow = TextOverflow.MiddleEllipsis,
                        onClickLabel = uiText(if (editing) "Close" else "Edit"))
                    // Only a connection error belongs under the address: while connected, an app error (a chat setting, a page's read) is about something else.
                    if (ui.error.isNotBlank() && verdict != ConnectionVerdict.Connected) { SettingsDivider(); SettingsErrorRow(uiText(ui.error), null, "", Modifier.testTag("connection-error")) }
                    if (editing) {
                        SettingsDivider()
                        SettingsTextFieldRow(uiText("Server address"), origin, { origin = it; addressRefused = "" }, placeholder = "https://…", enabled = !ui.loading, fieldTestTag = "connection-address")
                        if (addressRefused.isNotBlank()) SettingsErrorRow(uiText(addressRefused), null, "", messageTestTag = "connection-address-refused")
                        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp), horizontalArrangement = Arrangement.End) {
                            FilledTonalButton(onClick = {
                                runCatching { parseBeaconConnectInput(origin) }.onSuccess(vm::reopenSetupWizard).onFailure { addressRefused = appErrorText(it) }
                            }, enabled = !ui.loading && origin.isNotBlank(), modifier = Modifier.heightIn(min = 48.dp).testTag("connection-change-server")) { Text(uiText("Change server")) }
                        }
                    }
                }
                SettingsDivider()
                SettingsNavRow(uiText("Diagnose"), { vm.more("Connection doctor") }, icon = Icons.Rounded.MonitorHeart, testTag = "connection-doctor-open")
            }
        }
        item { PluginHealthSection(vm, pluginAbsent) }
        item { DevicesSettingsSection(vm, pluginAbsent) }
        item {
            SettingsSection(testTag = "settings-section:sign-out") {
                // 278: two choices on one row's confirm — sign out, or sign out and erase this phone before it is handed on.
                SettingsDestructiveRow(signOutLabel, { signOutAsk = true },
                    icon = Icons.AutoMirrored.Rounded.Logout, testTag = "connection-sign-out")
            }
        }
    }
    when {
        leavingErase ?: eraseAsk -> ErasePhoneConfirm(
            onConfirm = { leave(erase = true) }, onDismiss = { eraseAsk = false }, busy = leaving,
        )
        leaving || signOutAsk -> AlertDialog(
            onDismissRequest = { if (!leaving) signOutAsk = false },
            title = { Text(signOutTitle) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(signOutExplanation)
                    // 278: the second choice sits under the first, in the same confirm, so one tap opens neither.
                    TextButton(onClick = { signOutAsk = false; eraseAsk = true }, enabled = !leaving,
                        modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("connection-sign-out-erase"),
                        contentPadding = PaddingValues(0.dp)) {
                        Text(uiText("Sign out and erase this phone"), color = MaterialTheme.colorScheme.error)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { leave(erase = false) }, enabled = !leaving,
                    modifier = Modifier.heightIn(min = SettingsKit.TouchMin).testTag("connection-sign-out-confirm")) { if (leaving) BeaconDustCore(18.dp) else Text(signOutLabel) }
            },
            dismissButton = { TextButton(onClick = { signOutAsk = false }, enabled = !leaving, modifier = Modifier.heightIn(min = SettingsKit.TouchMin)) { Text(uiText("Cancel")) } },
        )
    }
}

@Composable
internal fun ErasePhoneConfirm(onConfirm: () -> Unit, onDismiss: () -> Unit, busy: Boolean = false) {
    SettingsConfirmDialog(
        title = uiText("Erase this phone?"),
        text = uiText("Everything Beacon keeps on this phone goes, and Beacon closes. It can't be undone."),
        confirmLabel = uiText("Erase and sign out"),
        onConfirm = onConfirm,
        onDismiss = onDismiss,
        confirmTestTag = "connection-sign-out-erase-confirm",
        busy = busy,
        modifier = Modifier.testTag("connection-erase-dialog"),
    )
}

/** Settings > App updates. The state lives in [dev.hermes.android.updates.UpdateManager], so a download goes on while this page is closed. */
@Composable private fun AppUpdates(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val call by vm.app.calls.state.collectAsStateWithLifecycle()
    val incoming by vm.incomingBusy.collectAsStateWithLifecycle()
    val pluginAbsent = ui.bootstrap.optJSONObject("optional_features")?.optString("plugin") == "absent"
    AppUpdateScreen(vm.app.updates, vm.client, ui.connected, pluginAbsent, callBusy = call.active || incoming || call.state == "ending")
}

@Composable private fun AppearanceSettings(vm: BeaconViewModel) {
    val prefs by vm.preferences.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val noLanguagePage = uiText("This phone has no language page")
    // Idea 84: Android 13's own per-app language page, with the words its own list shows; an older phone keeps the system language only.
    val languagePage: (() -> Unit)? = remember(context) {
        if (android.os.Build.VERSION.SDK_INT < 33) null else ({
            runCatching {
                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_APP_LOCALE_SETTINGS,
                    android.net.Uri.parse("package:${context.packageName}")))
            }.onFailure { vm.notice(noLanguagePage) }
            Unit
        })
    }
    val languageName = remember(context) { if (android.os.Build.VERSION.SDK_INT < 33) "" else appLanguageName(context) }
    AppearanceContent(prefs.theme, prefs.skin, rememberAppearanceSwatches(), { vm.nativePreferences(json("theme" to it)) }, { vm.nativePreferences(json("skin" to it)) },
        onLanguage = languagePage, languageName = languageName, messageTextSize = prefs.messageTextSize, onMessageTextSize = { vm.nativePreferences(json("message_text_size" to it)) })
}

/** The language Beacon speaks now, named in its own words ("العربية"); empty when the phone's own language is the one. */
@androidx.annotation.RequiresApi(33)
internal fun appLanguageName(context: android.content.Context): String {
    val chosen = runCatching { context.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales?.takeIf { !it.isEmpty }?.get(0) }.getOrNull()
        ?: return ""
    return chosen.getDisplayName(chosen).replaceFirstChar(Char::uppercase)
}

/**
 * 391: the colour styles' own inks, read once per process. They used to be read from the assets on every visit, so the first frame
 * of every visit drew empty squares and the page popped in under the reader's thumb; the palettes do not change while the app runs.
 */
internal object AppearancePalettes {
    private val light = java.util.concurrent.ConcurrentHashMap<String, Pair<Color, Color>>()
    private val dark = java.util.concurrent.ConcurrentHashMap<String, Pair<Color, Color>>()

    fun cached(darkTheme: Boolean): Map<String, Pair<Color, Color>> = (if (darkTheme) dark else light).toMap()

    fun fill(darkTheme: Boolean, colors: Map<String, Pair<Color, Color>>) = (if (darkTheme) dark else light).putAll(colors)

    /** The tile a [skin] draws in this theme; absent only before the first process-wide read lands. */
    fun ink(skin: String, darkTheme: Boolean): Pair<Color, Color>? = (if (darkTheme) dark else light)[skin]

    internal fun clear() { light.clear(); dark.clear() }
}

/** One tile per colour style, each in that style's own accent and background for the current theme. */
@Composable internal fun rememberAppearanceSwatches(): List<SettingsSwatch> {
    val context = LocalContext.current
    val dark = MaterialTheme.colorScheme.background.luminance() < .5f
    val configuration = androidx.compose.ui.platform.LocalConfiguration.current
    val wallpaper = remember(context, dark, configuration) { if (android.os.Build.VERSION.SDK_INT >= 31) {
        if (dark) androidx.compose.material3.dynamicDarkColorScheme(context) else androidx.compose.material3.dynamicLightColorScheme(context)
    } else null }
    // The first read of the process fills the cache; every later visit draws its tiles on the first frame.
    val colors by produceState<Map<String, Pair<Color, Color>>>(AppearancePalettes.cached(dark), dark) {
        value = AppearancePalettes.cached(dark)
        if (value.size == NativeSkins.size - 1) return@produceState
        value = withContext(Dispatchers.Default) {
            runCatching {
                val palettes = (context.applicationContext as dev.hermes.android.BeaconApplication).skinPalettes
                // Default draws the glass look, so its tile shows the glass scheme, not the palette entry nothing renders.
                val glass = glassColorScheme(if (dark) DarkGlassTokens else LightGlassTokens)
                NativeSkins.mapNotNull { skin ->
                    if (skin == "default") return@mapNotNull skin to (glass.primary to glass.background)
                    val values = palettes.optJSONObject(skin)?.optJSONObject(if (dark) "dark" else "light") ?: return@mapNotNull null
                    nativeSkinColorScheme(values, dark).let { skin to (it.primary to it.background) }
                }.toMap().also { AppearancePalettes.fill(dark, it) }
            }.getOrDefault(emptyMap())
        }
    }
    return NativeSkins.filter { android.os.Build.VERSION.SDK_INT >= 31 || it != "wallpaper" }.map { skin ->
        val ink = if (skin == "wallpaper") wallpaper?.let { it.primary to it.background } else colors[skin]
        SettingsSwatch(skin, uiText(skinLabels.getValue(skin)), ink?.first, ink?.second)
    }
}

/** The Appearance page: the theme (System, Dark, Light) and the colour style. Text size, language, text direction and motion follow the phone's own settings. */
@Composable internal fun AppearanceContent(theme: String, skin: String, swatches: List<SettingsSwatch>, onTheme: (String) -> Unit, onSkin: (String) -> Unit,
    /** Idea 84: Android's own app-language page for Beacon, on Android 13+ only; null on a phone that has no such page. */
    onLanguage: (() -> Unit)? = null, languageName: String = "", messageTextSize: String = "normal", onMessageTextSize: (String) -> Unit = {}) {
    val themes = listOf("system", "dark", "light")
    // The preview follows the thumb; the choice is saved when it is let go.
    var dragged by remember(messageTextSize) { mutableStateOf<Float?>(null) }
    val sizeAt = dragged?.roundToInt() ?: MessageTextSizes.indexOf(messageTextSize.takeIf { it in MessageTextSizes } ?: "normal")
    val textScale = messageTextScale(MessageTextSizes[sizeAt])
    SettingsList(testTag = "appearance-settings") {
        item { CompositionLocalProvider(LocalMessageTextScale provides textScale) { AppearancePreview() } }
        item {
            SettingsSection(testTag = "settings-section:Theme") {
                SettingsChoiceRow(
                    uiText("Theme"), theme, themes, onTheme,
                    icon = Icons.Rounded.Palette, optionLabels = settingsThemeLabels,
                    optionIcons = mapOf("system" to Icons.Rounded.BrightnessAuto, "dark" to Icons.Rounded.DarkMode, "light" to Icons.Rounded.LightMode),
                    optionTestTags = choiceTags("Theme", themes), style = ChoiceStyle.Auto, fitSegments = true,
                )
            }
        }
        item {
            SettingsSection {
                val title = uiText("Message text size")
                val percent = "${(textScale * 100).roundToInt()}%"
                Column(Modifier.settingsLookupTarget(title).fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                        Text(percent, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Slider(sizeAt.toFloat(), { dragged = it }, Modifier.testTag("message-text-size").semantics { contentDescription = title; stateDescription = percent },
                        valueRange = 0f..MessageTextSizes.lastIndex.toFloat(), steps = MessageTextSizes.size - 2, colors = beaconSliderColors(),
                        onValueChangeFinished = { dragged?.let { onMessageTextSize(MessageTextSizes[it.roundToInt()]) } })
                }
            }
        }
        if (onLanguage != null) item {
            SettingsSection(testTag = "settings-section:Language") {
                SettingsNavRow(uiText("Language"), onLanguage, icon = Icons.Rounded.Translate, value = languageName, external = true, testTag = "appearance-language")
            }
        }
        item {
            SettingsSection(uiText("Color style"), testTag = "settings-section:Color style") {
                SettingsSwatchPicker(swatches, skin, onSkin)
            }
        }
    }
}
