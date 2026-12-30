package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import dev.hermes.android.core.copy
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.appErrorText
import dev.hermes.android.data.PENDING_CHANGES_PATH
import dev.hermes.android.data.WaitingChange
import dev.hermes.android.data.curatorReport
import dev.hermes.android.data.parseNativeSkills
import dev.hermes.android.data.parseWaitingChanges
import dev.hermes.android.data.waitingCounts
import dev.hermes.android.parseBotSummaries
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable internal fun NativePhonePreferences(vm: BeaconViewModel, page: String) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val target by vm.settingsProfile.collectAsStateWithLifecycle()
    val profileClient = vm.settingsProfileClient()
    val memoryPageSettings = rememberNativeHermesPageSettings(vm, profileClient, enabled = page == "Memory")
    val profile = target.ifBlank { ui.profile }
    val namedRows = namedProfiles(vm, data["navigation-profiles"]?.rows("profiles").orEmpty())
    val profileName = if (profile.isBlank()) "" else profileNamer(vm, data["navigation-profiles"]?.rows("profiles").orEmpty())(profile)
    val editor = vm.phoneSettings
    val roster by vm.botMode.state.collectAsStateWithLifecycle()
    val choosing by vm.settingsProfileSelecting.collectAsStateWithLifecycle()
    val liveSkills by editor.skills.collectAsStateWithLifecycle()
    val liveMemory by editor.memory.collectAsStateWithLifecycle()
    val hubBusy by vm.skillHub.busy.collectAsStateWithLifecycle()
    val hubState by vm.skillHub.state.collectAsStateWithLifecycle()
    // Row 549: the skill the catalogue's Remove row is removing now, by Hermes' list name.
    val hubBinding by vm.skillHub.binding.collectAsStateWithLifecycle()
    val hubRemoving = if (hubBusy == "uninstall" && hubBinding == vm.skillHub.bindingFor(profile)) hubState.preview?.let { p -> hubState.installedNames[p.identifier]?.takeIf(String::isNotBlank) ?: p.name } else null
    // Until the editor holds this profile's lists (a cold start still reconnecting, or offline), the saved copy of this account and profile shows; with no client it is read-only.
    val savedOwner = profileClient?.scope ?: if (target.isBlank()) vm.restoredScope() else null
    val savedSkills = savedOwner?.takeIf { page == "Skills" && liveSkills.skills.isEmpty() && !liveSkills.editing }?.let { vm.screens.exact(it, "settings:skills")?.value }
    val savedMemory = savedOwner?.takeIf { page == "Memory" && liveMemory.documents.isEmpty() && liveMemory.editing.isBlank() }?.let { vm.screens.exact(it, "settings:memory")?.value }
    val seeded = savedSkills != null || savedMemory != null
    val offlineCopy = seeded && profileClient == null
    val skills = if (savedSkills != null) remember(savedSkills, liveSkills) { liveSkills.copy(skills = parseNativeSkills(savedSkills.copy())) } else liveSkills
    val memory = if (savedMemory != null) remember(savedMemory, liveMemory) { savedMemoryState(savedMemory, liveMemory.scope)?.copy(loading = liveMemory.loading, error = liveMemory.error) ?: liveMemory } else liveMemory
    var discard by remember { mutableStateOf<(() -> Unit)?>(null) }
    // 372: the writes Hermes holds for this profile, each on its own page as its Settings row counts them, their receipts, and Hermes' tidy-up report (377).
    val pendingKey = "native-pending:$profile"
    val curatorKey = "native-curator:$profile"
    val pendingRecord = data[pendingKey]
    val hasWaiting = remember(pendingRecord, page) { pendingRecord?.let(::waitingCounts)?.let { (memory, skills) -> (if (page == "Skills") skills else memory) > 0 } == true }
    var decoded by remember(profile, ui.origin, ui.owner) { mutableStateOf<Pair<JSONObject, List<WaitingChange>>?>(null) }
    LaunchedEffect(pendingRecord, profile, ui.origin, ui.owner) {
        decoded = pendingRecord?.takeIf { hasWaiting }?.let { it to withContext(Dispatchers.Default) { parseWaitingChanges(it) } }
    }
    val waitingLoading = hasWaiting && decoded?.first !== pendingRecord
    val waiting = decoded?.second.orEmpty()
    val decisions by vm.waitingDecisions.collectAsStateWithLifecycle()
    val receipts = decisions[savedOwner].orEmpty()
    val running = remember(receipts) { receipts.values.filter { it.running }.mapTo(mutableSetOf()) { it.change.id } }
    val decided = remember(receipts) { receipts.filterValues { !it.running && it.refusal.isBlank() }.mapValues { it.value.approve } }
    val answers = remember(receipts) { receipts.mapValues { it.value.answer } }
    val refused = remember(receipts) { receipts.filterValues { it.refusal.isNotBlank() }.mapValues { it.value.refusal } }
    val cards = remember(receipts, waiting, page) {
        val listed = waiting.associateBy { it.id }
        (receipts.values.map { if (it.canRetry) listed[it.change.id] ?: it.change else it.change } + waiting).filter { (it.subsystem == "memory") != (page == "Skills") }.distinctBy { it.id }
    }
    val decide: (WaitingChange, Boolean) -> Unit = { change, approve -> savedOwner?.let { vm.decideSettingsChange(it, change, approve) } }
    val curatorRecord = data[curatorKey]
    val curator = remember(curatorRecord, vm.client == null) { curatorReport(curatorRecord, offline = vm.client == null) }
    val curatorFailed = curator == null && recordError(curatorRecord).isNotBlank()
    val curatorBusy = curatorKey in vm.refreshing.collectAsStateWithLifecycle().value
    val saving = if (page == "Skills") skills.saving else memory.saving
    val dirty = if (page == "Skills") skills.editing && skills.draft != skills.content?.content
        else memory.editing.isNotBlank() && memory.draft != memory.documents.firstOrNull { it.target == memory.editing }?.content
    fun leave(action: () -> Unit) { if (!saving) { if (dirty) discard = action else action() } }
    val back = {
        leave {
            if (page == "Skills" && skills.editing) editor.skillEdit(false)
            else if (page == "Skills" && skills.selected != null) { editor.closeSkill(); if (skills.alone) vm.backFromSettings() }
            else if (page == "Memory" && memory.editing.isNotBlank()) editor.editMemory("")
            else vm.backFromSettings()
        }
    }
    rememberPredictiveBackState(true, back)
    LaunchedEffect(page, ui.origin, ui.owner, ui.profile, ui.connected, vm.client, target, profileClient) {
        // The account row may not have been opened yet on a cold process; bind must see its saved copy before it seeds the page.
        savedOwner?.let { vm.screens.open(it) }
        editor.bind()
        if (page == "Skills") editor.loadSkills(force = false) else editor.loadMemory(force = false)
    }
    // Another profile's page reads and writes through that profile's own client: the phone refuses the signed-in one for it.
    fun readPending(force: Boolean) = vm.loadSettingsProfile(pendingKey, PENDING_CHANGES_PATH, profile, force)
    fun readCurator() = vm.loadSettingsProfile(curatorKey, "/api/curator", profile, force = true)
    // The waiting list and the tidy-up report are the same two reads on both pages, taken once when the page opens.
    LaunchedEffect(page, ui.origin, ui.owner, ui.profile, ui.connected, vm.client, profileClient) {
        if (!ui.connected) return@LaunchedEffect
        readPending(false)
        // Hermes runs a tidy-up in the background, so a kept report is never "fresh": it paints at once and the read runs behind it.
        if (page == "Skills") readCurator()
    }
    fun curate(path: String, method: String, data: JSONObject? = null) {
        val mine = vm.profileSettingsClient(profile) ?: return vm.notice(OfflineReadError)
        vm.viewModelScope.launch {
            runCatching { mine.nativeGet(path, mapOf("profile" to profile), method = method, data = data) }.onFailure { vm.notice(appErrorText(it)) }
            readCurator()
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalWaitingRefusalPage provides (vm to savedOwner)) {
    Column(Modifier.fillMaxSize()) {
        // In Bot Mode the page belongs to a bot: its avatar and name, as Bot Mode shows bots, not the word Profile. While another bot is being
        // chosen the page names nobody, so it never shows one bot's name over another's notes.
        val botMode = ui.botModeEnabled && profile.isNotBlank() && !choosing
        val botTitle = if (botMode) roster.bots.firstOrNull { it.profile == profile }?.let { botName(it, namedRows) } ?: profileName else profileName
        Header(uiText(settingsLabel(page)), subtitle = if (ui.botModeEnabled) (if (botMode) botTitle else "") else if (profileName.isBlank()) "" else joinDots(uiText("Profile"), profileName), back = if (page == "Skills" && skills.selected == null) null else back, menu = LocalOpenNavigationMenu.current,
            glyphDestination = "Memory".takeIf { page == "Memory" }, titleMaxLines = 2) {
            if (botMode) ChatAvatar(botTitle, profile, Modifier.testTag("bot-page-avatar"), size = 32.dp)
            if (page == "Memory") SettingsIconButton(Icons.Rounded.Refresh, uiText("Refresh memory"), { editor.loadMemory() }, enabled = profileClient != null && !memory.loading && !memory.saving && memory.editing.isBlank())
            else SettingsIconButton(Icons.Rounded.Refresh, uiText("Refresh skills"), { skills.selected?.let(editor::openSkill) ?: editor.loadSkills() }, enabled = profileClient != null && !skills.loading && !skills.saving && !skills.editing)
        }
        // The editor is still binding to this profile: a placeholder page with the thin bar, not a lone progress line.
        // Chat join: CACHEFIX-A shows the saved copy here (seeded); CACHEFIX-B binds the editor to the restored account before the client exists.
        if (!seeded && editor.scopeKey != (profileClient?.scope?.key ?: vm.settingsRestoredScopeKey)) SettingsList(refreshing = true, testTag = "settings-binding") { item { SettingsSection(testTag = "settings-binding-section") { SettingsSkeletonRows(3) } } }
        else if (page == "Skills") {
            val instructions: @Composable (String) -> Unit = { Markdown(skillInstructionBody(it), vm) }
            NativeSkillsScreen(skills, editor::skillSearch, { editor.openSkill(it, alone = false) },
                onBack = { leave(editor::closeSkill) }, onToggle = editor::toggleSkill,
                onEdit = { editing -> if (editing) editor.skillEdit(true) else leave { editor.skillEdit(false) } },
                onDraft = editor::skillDraft, onSave = editor::saveSkill,
                onRetry = { if (skills.editing) leave { editor.skillEdit(false); skills.selected?.let(editor::openSkill) } else skills.selected?.let(editor::openSkill) ?: editor.loadSkills() },
                renderInstructions = instructions, readOnly = offlineCopy, hasSavedContent = editor::hasSavedSkill,
                waiting = cards, decided = decided, answers = answers, onDecide = decide, refused = refused, waitingLoading = waitingLoading, running = running,
                onSkillSeen = editor::skillsSeen,
                curator = curator, curatorBusy = curatorBusy, curatorFailed = curatorFailed,
                onCuratorRetry = { readCurator() },
                // 377: Hermes' own two controls; each answers with a fresh report, so the card shows the state the tap made.
                onCuratorRun = { curate("/api/curator/run", "POST") },
                onCuratorPause = { paused -> curate("/api/curator/paused", "PUT", JSONObject().put("paused", paused)) },
                onPin = editor::pinSkill, onLock = editor::lockSkill, onRemove = editor::removeSkill, otherRemoving = hubRemoving,
                hub = { NativeSkillsHub(vm, profile, instructions) })
        }
        else {
            val asked = vm.learningOpen("Memory", savedOwner).orEmpty()
            NativeMemoryScreen(memory, editor::editMemory, editor::memoryDraft, editor::saveMemory,
                onCancel = { leave { editor.editMemory("") } }, onRetry = { editor.loadMemory() }, renderNotes = { Markdown(it, vm) }, readOnly = offlineCopy,
                waiting = cards, decided = decided, answers = answers, onDecide = decide, refused = refused, onSeen = editor::memorySeen, waitingLoading = waitingLoading, running = running,
                memoryEnabled = memoryPageSettings.state.takeIf { it.loaded && !it.unavailable }?.settings?.opt("memory.memory_enabled") as? Boolean,
                hermesSettings = memoryPageSettings.settings?.let { { NativeMemoryPageSettings(memoryPageSettings) } },
                asked = asked, askedTouched = vm.learningTouched(asked), onAskedTouched = { vm.touchLearningOpen(asked) })
        }
    }
    }
    discard?.let { action -> AlertDialog(onDismissRequest = { discard = null }, title = { Text(uiText("Discard unsaved changes?")) },
        text = { Text(uiText(if (page == "Memory") "Your saved notes stay unchanged." else "Your saved instructions stay unchanged.")) },
        confirmButton = { TextButton(onClick = { discard = null; action() }) { Text(uiText("Discard changes")) } },
        dismissButton = { TextButton(onClick = { discard = null }) { Text(uiText("Keep editing")) } }) }
}

@Composable internal fun NativeServerPage(vm: BeaconViewModel, page: String, backGesture: Boolean = false) {
    if (backGesture) rememberPredictiveBackState(true, vm::backFromSettings)
    val ui by vm.ui.collectAsStateWithLifecycle()
    val state by vm.phoneSettings.server.collectAsStateWithLifecycle()
    val appPreferences by vm.preferences.collectAsStateWithLifecycle()
    val sendLogResult by vm.sendLogResult.collectAsStateWithLifecycle()
    val sendLogBusy by vm.sendLogBusy.collectAsStateWithLifecycle()
    val hostScope = vm.client?.scope ?: vm.restoredScope()
    val backupSettings = rememberNativeHermesPageSettings(vm, vm.settingsProfileClient(), enabled = serverCheckpointPage(page))
    var confirm by remember { mutableStateOf(false) }
    val callBlocksUpdate = uiText("End the current call before updating Hermes.")
    LaunchedEffect(page, ui.origin, ui.owner, ui.profile, ui.connected, vm.client, hostScope) {
        // A cold process opens the saved row first, so bind can seed this page before its refresh starts.
        hostScope?.let { vm.screens.open(it) }
        vm.phoneSettings.bind(); vm.phoneSettings.seedSaved(); vm.phoneSettings.loadServer(page)
        while ((page == "Server updates" || page == "System") && ui.connected) { delay(15_000); vm.phoneSettings.resumeServerUpdate() }
    }
    Column(Modifier.fillMaxSize()) {
        // The checkpoints page is named for what it holds: the earlier versions of changed files.
        val backups = serverCheckpointPage(page)
        Header(if (backups) uiText("Earlier versions") else uiText(settingsLabel(page)), "", back = { vm.backFromSettings() }, menu = LocalOpenNavigationMenu.current, titleMaxLines = 2, actions = {
            SettingsIconButton(Icons.Rounded.Refresh, uiText(if (page == "Server updates") "Refresh update status" else "Refresh"), { vm.phoneSettings.loadServer(page) }, enabled = !state.loading)
        })
        // The copy the phone already holds is this page's first frame: a start that has not been answered yet is not an empty answer.
        val saved = remember(page, hostScope?.key) { hostScope?.let { vm.phoneSettings.savedServerPage(page, it) } }
        val base = if (!state.asked && saved != null) saved.copy(loading = state.loading, error = state.error, notice = state.notice) else state
        // Until Hermes has been asked, an empty page is not an answer: it says it is checking, never "no backups" or "isn't available".
        val shown = if (base.asked || serverHasCache(page, base) || base.error.isNotBlank() || vm.client == null && !ui.loading && !ui.restoringSession) base else base.copy(loading = true)
        NativeServerSettings(page, shown, { vm.phoneSettings.loadServer(page, force = true) },
            onApplyUpdate = { if (vm.app.calls.state.value.active) vm.notice(callBlocksUpdate) else confirm = true },
            onLogFile = vm.phoneSettings::logFile, onLogSearch = vm.phoneSettings::logSearch, onLogLevel = vm.phoneSettings::logLevel,
            onReviewUnknown = { vm.phoneSettings.clearReviewedUpdate() },
            onUpdateNow = vm.phoneSettings::updateNow, onCancelUpdate = vm.phoneSettings::cancelWaitingUpdate,
            sendLogs = appPreferences.sendAppLogs, onSendLogs = vm::setSendAppLogs, onSendLogsNow = vm::sendAppLogNow,
            sendLogResult = sendLogResult, sendLogBusy = sendLogBusy, vm = vm,
            pageSettings = backupSettings.settings?.let { { NativeFileBackupsPageSettings(backupSettings) } })
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, title = { Text(uiText("Update Hermes on your computer?")) },
        text = { Text(uiText("Hermes may reconnect while updating.")) },
        confirmButton = { TextButton(onClick = { confirm = false; if (!vm.app.calls.state.value.active) vm.phoneSettings.applyServerUpdate() else vm.notice(callBlocksUpdate) }) { Text(uiText("Apply update")) } },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text(uiText("Cancel")) } })
}

@Composable internal fun NativeProfilesPage(vm: BeaconViewModel, settingRoute: String = "") {
    if (providerDefaultsRoute(settingRoute)) { ProviderDefaultsRedirect(vm, settingRoute); return }
    if (nativeHermesSettingPage(settingRoute) != null) { NativeProfileSettingPage(vm, settingRoute); return }
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val profileCatalog = data["navigation-profiles"]
    val profileRows = profileCatalog?.rows("profiles").orEmpty()
    val profileLoading = ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading"))
    val liveBots by vm.phoneSettings.bots.collectAsStateWithLifecycle()
    val target by vm.settingsProfile.collectAsStateWithLifecycle()
    val selecting by vm.settingsProfileSelecting.collectAsStateWithLifecycle()
    val profileClient = vm.settingsProfileClient()
    val hermes = rememberProfileHermesUiSession(vm, profileClient, enabled = liveBots.selected != null)
    val focusedSetting = profileSettingId(settingRoute)
    val moreOpen = settingRoute == PROFILE_HERMES_MORE_ROUTE || focusedSetting?.let(::profileHermesIsMoreSetting) == true
    val moreFocus = focusedSetting.takeIf { moreOpen }
    // The list opens with the profiles last saved for this account and profile, before the first read (and before the client exists).
    val savedBotsScope = vm.client?.scope ?: vm.restoredScope()
    val savedBots = if (liveBots.profiles.isEmpty() && liveBots.selected == null) savedBotsScope?.let { vm.screens.exact(it, "settings:bots")?.value }?.let { stored -> runCatching { parseBotSummaries(stored.copy()) }.getOrNull() } else null
    val state = if (!savedBots.isNullOrEmpty()) liveBots.copy(profiles = savedBots) else liveBots
    val models by vm.phoneSettings.botModels.collectAsStateWithLifecycle()
    // 386: the open profile's Memory row wears the page's own ring. The editor's live page answers only for the profile it was bound to;
    // another profile's row reads the copy the phone saved for it, and a fill neither of them knows draws no ring at all.
    val openProfile = state.selected?.profile.orEmpty()
    val liveMemory by vm.phoneSettings.memory.collectAsStateWithLifecycle()
    val memoryOwner = vm.client?.scope ?: vm.restoredScope()
    val memoryFill = remember(liveMemory, memoryOwner, openProfile) {
        val scoped = memoryOwner?.takeIf { openProfile.isNotBlank() }?.copy(profile = openProfile)
        val page = when {
            scoped == null -> null
            liveMemory.scope == scoped.key -> liveMemory
            else -> savedMemoryState(vm.screens.exact(scoped, "settings:memory")?.value, scoped.key)
        }
        page?.let(::memoryRowFill)
    }
    val admin by vm.profileAdmin.state.collectAsStateWithLifecycle()
    var creating by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf("") }
    var describing by rememberSaveable { mutableStateOf(false) }
    var instructing by rememberSaveable { mutableStateOf(false) }
    var renaming by rememberSaveable { mutableStateOf("") }
    fun leave(action: () -> Unit) { if (!state.saving) action() }
    // A deep link (the hub's Approvals row, search or a chat command) opens the active profile for one control, so Back leaves the page, not only the profile.
    val back = { leave { if (state.editing) vm.phoneSettings.editBot(false) else if (state.selected != null && focusedSetting == null) vm.closeSettingsProfile() else vm.backFromSettings() } }
    val pageBack = if (moreOpen) ({ vm.backFromSettings() }) else back
    rememberPredictiveBackState(true, pageBack)
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected, vm.client) {
        // A cold process opens the saved row first: the list and the open profile's cached detail then seed this frame.
        savedBotsScope?.let { vm.screens.open(it) }
        vm.phoneSettings.bind(); vm.phoneSettings.loadBots(); if (ui.connected) vm.ensureLoaded("navigation-profiles", "/api/profiles")
    }
    LaunchedEffect(settingRoute, ui.profile, state.selected?.profile, selecting) {
        // The copy still drawn while the page leaves opens nothing.
        if (normalizeSettingsPage(vm.ui.value.morePage) == settingRoute && profileRouteSelectsActiveProfile(settingRoute, state.selected?.profile, ui.profile, selecting)) vm.inspectSettingsProfile(ui.profile)
    }
    // Once a deep link has left Settings' page, its profile closes too, so the Profiles row opens on the list.
    DisposableEffect(focusedSetting) { onDispose { if (focusedSetting != null && vm.ui.value.let { it.tab != "More" || it.morePage.isBlank() }) vm.phoneSettings.closeBot() } }
    // "Profile settings" on a bot in Bot Mode lands here with that profile asked for: show it once the list has loaded.
    LaunchedEffect(admin.open, state.loading, state.profiles) {
        if (admin.open.isNotBlank() && !state.loading && state.profiles.any { it.profile == admin.open }) { val profile = admin.open; vm.profileAdmin.opened(); vm.inspectSettingsProfile(profile) }
    }
    // Older recoverable model drafts were stored under the chat profile even when they edited another profile.
    LaunchedEffect(state.selected?.profile, state.editing, target, selecting) {
        val selected = state.selected?.profile
        if (state.editing && selected != null && selected != target.ifBlank { ui.profile } && !selecting) vm.inspectSettingsProfile(selected)
        else if (state.editing && selected != null && !selecting) vm.loadModelCatalog(selected)
    }
    // A profile that was open and is no longer in the list (deleted here or on the computer) closes back to the list.
    LaunchedEffect(state.profiles, state.loading) { state.selected?.profile?.let { open -> if (!state.loading && state.profiles.isNotEmpty() && state.profiles.none { it.profile == open }) vm.closeSettingsProfile() } }
    val openProfilePage: (String, String) -> Unit = { profile, page ->
        leave { if (state.editing) vm.phoneSettings.editBot(false); vm.openSettingsProfileTool(profile, page) }
    }
    val focusSpecLabel = when (val id = focusedSetting) {
        null, "", "approvals", "default-model" -> null
        "write-description" -> uiText("Description")
        else -> profileHermesSpec(id)?.label?.let { uiText(it) }
            ?: ProfileHermesSearchRows.firstOrNull { profileSettingId(it.route) == id }?.label?.let { uiText(it) }
    }
    val outerLookup = LocalSettingsLookup.current
    var focusPending by rememberSaveable(settingRoute) { mutableStateOf(focusSpecLabel != null && outerLookup == null) }
    SettingsLookupHost(if (outerLookup == null && focusPending) focusSpecLabel else null, { focusPending = false }, fromSearch = false) {
    Column(Modifier.fillMaxSize()) {
        Header(uiText(if (moreOpen) "More" else if (focusedSetting == "approvals") "Approvals" else "Profiles"), back = pageBack, menu = LocalOpenNavigationMenu.current, titleMaxLines = 2)
        if (moreOpen) NativeProfileHermesMorePage(hermes, moreFocus, openProfilePage)
        else
        NativeBotSettings(if (selecting) state.copy(loading = true) else state, { profile -> vm.inspectSettingsProfile(profile, vm.cachedProfileBot(profile)) }, { leave(vm::closeSettingsProfile) }, { vm.phoneSettings.editBot(true) },
            vm.phoneSettings::botDraft, vm.phoneSettings::saveBot, { leave { vm.phoneSettings.editBot(false) } },
            onSettings = openProfilePage,
            onRefresh = { state.selected?.let { vm.phoneSettings.openBot(it.profile, vm.cachedProfileBot(it.profile)) } ?: vm.phoneSettings.loadBots() }, models = models,
            onEditDescription = { vm.profileAdmin.clearError(); describing = true }, onEditInstructions = { vm.profileAdmin.clearError(); instructing = true },
            profileLabel = profileNamer(vm, profileRows).let { title -> { profile -> if (profileLoading) profileDisplayLabel(profile, profileRows, true) else title(profile) } },
            onNewProfile = { creating = true }, canDelete = vm::canDeleteProfile, onDelete = { deleting = it },
            activeProfile = ui.profile, approvals = { ProfileApprovalSettings(vm) }, readOnly = vm.settingsProfileClient() == null,
            profileRows = profileRows, memoryFill = memoryFill,
            focusDefaultModel = focusedSetting == "default-model", focusVisit = hermes.visit, focusSetting = focusedSetting, onPickModel = vm.phoneSettings::pickBotModel,
            modelGroups = hermes.groups, modelCatalogLoaded = hermes.catalogLoaded,
            onModelRefresh = { state.selected?.let { vm.loadModelCatalog(it.profile, refresh = true) } },
            hermesModels = { NativeProfileHermesModels(hermes, focusedSetting) }, hermesMemory = { NativeProfileHermesMemory(hermes, openProfilePage) },
            hermesBehavior = { NativeProfileHermesBehavior(hermes, focusedSetting) },
            hermesMore = { NativeProfileHermesMoreEntry(hermes) { vm.more(if (focusedSetting == "approvals") profileSettingRoute("approval-wait") else PROFILE_HERMES_MORE_ROUTE) } },
            onRename = { vm.profileAdmin.clearError(); renaming = it })
    }
    }
    state.selected?.let { bot ->
        if (describing) EditRoleDialog(bot.profile, bot.description, admin, onSave = { text -> vm.profileAdmin.setRole(bot.profile, text) { vm.phoneSettings.botEdited(bot.profile, description = it) } },
            onDismiss = { describing = false }, title = uiText("Edit description"), label = uiText("Description"),
            onWrite = { vm.profileAdmin.describeAuto(bot.profile) { vm.phoneSettings.botEdited(bot.profile, description = it) } })
        if (instructing) EditInstructionsDialog(bot.profile, bot.soul, admin, onSave = { text -> vm.profileAdmin.setInstructions(bot.profile, text) { vm.phoneSettings.botEdited(bot.profile, soul = it) } },
            onDismiss = { instructing = false })
    }
    if (creating) NewProfileDialog(namedProfiles(vm, profileRows).map { it.string("name") to it.string("display_name") }, admin,
        onCreate = { name, from, role -> vm.profileAdmin.create(name, from, role, profileRows.map { it.string("name") }) }, onDismiss = { creating = false })
    val deletable = deleting.isNotBlank() && vm.canDeleteProfile(deleting)
    LaunchedEffect(deleting, deletable) { if (deleting.isNotBlank() && !deletable) deleting = "" }
    if (deletable) DeleteProfileDialog(deleting, profileDisplayName(deleting, namedProfiles(vm, profileRows)), bot = false, admin = admin, onDelete = { vm.deleteProfile(deleting) }, onDismiss = { deleting = "" })
    if (renaming.isNotBlank()) {
        val names = profileRows.map { it.string("name") } + state.profiles.map { it.profile }
        val call by vm.app.calls.state.collectAsStateWithLifecycle()
        RenameProfileDialog(renaming, names, admin, calling = call.active, onRename = { vm.renameProfile(renaming, it, names) }, onDismiss = { renaming = "" })
    }
    LaunchedEffect(creating, deleting) { vm.profileAdmin.clearError() }
}

private val skillDivider = Regex("(?m)^---[ \t]*$")
internal fun skillInstructionBody(source: String): String {
    val text = source.removePrefix("\uFEFF").replace("\r\n", "\n")
    val opening = skillDivider.find(text)?.takeIf { it.range.first == 0 } ?: return text
    val closing = skillDivider.find(text, opening.range.last + 1) ?: return text
    return text.substring(closing.range.last + 1).trimStart('\n')
}
