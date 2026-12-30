package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Forum
import androidx.compose.material.icons.rounded.ChatBubbleOutline
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.botCutOff
import dev.hermes.android.data.BotModeBot
import dev.hermes.android.data.BotModeSpace
import dev.hermes.android.data.NativeBotModeState
import dev.hermes.android.data.botModePollMillis
import dev.hermes.android.tasks.upNextAway
import kotlinx.coroutines.delay
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.json.JSONObject

// Bot Mode's roster (the drawer's list and the home screen share the rows in BotTeammates.kt) and the shared space's menu.

/**
 * The dialog slot of the Bot Mode drawer: New bot and New space sit in SidebarNavigation, above the roster, but open the roster's own
 * dialogs. Null when SidebarNavigation is not inside this drawer.
 */
internal val LocalBotModeDialog = compositionLocalOf<MutableState<String>?> { null }

/** Until Hermes (or the list saved on this phone) has answered, "no bots" and "no shared spaces" are not known: a skeleton stands in. A failed first read shows its error, not a skeleton. */
internal fun botModeAwaitingList(state: NativeBotModeState): Boolean = !state.loaded && state.error.isBlank() && state.bots.isEmpty() && state.spaces.isEmpty()
/** An empty state may be shown only after a list has answered and no read is running over it. */
internal fun botModeEmptyKnown(state: NativeBotModeState): Boolean = state.loaded && !state.loading

internal enum class BotModeBack { Home, LeaveMode, None }
/** System Back: out of a bot or space to Bot Mode's home, out of the home to normal chats; nothing while the mode is switching. */
internal fun botModeBack(state: NativeBotModeState, switching: Boolean): BotModeBack = when {
    state.activeBot != null || state.openingBot != null || state.selectedSpace.isNotBlank() -> BotModeBack.Home
    switching -> BotModeBack.None
    else -> BotModeBack.LeaveMode
}

/** Where the cold-start list is read from before the app is connected: the screen cache entry [NativeBotModeController] saves. */
internal const val BOT_MODE_ROSTER_KEY = "bot-mode:roster"

@Composable fun NativeBotModeSidebar(vm: BeaconViewModel, modifier: Modifier = Modifier, beforeRoster: @Composable () -> Unit = {}) {
    val state by vm.botMode.state.collectAsState()
    val ui by vm.ui.collectAsState()
    val data by vm.data.collectAsState()
    val profileRows = namedProfiles(vm, data["navigation-profiles"]?.rows("profiles").orEmpty())
    val dialog = rememberSaveable { mutableStateOf("") }
    val is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val you = uiText("You")
    LaunchedEffect(ui.origin, ui.owner, ui.connected) { if (ui.connected) vm.ensureLoaded("navigation-profiles", "/api/profiles") }
    LaunchedEffect(vm.botMode) { vm.botMode.refresh(silent = true) }
    // Each bot's Bot Chat that holds a reply Hermes lost in a restart gets "Reply cut off" on its row (the plugin finds the chat; nothing is opened).
    LaunchedEffect(state.bots.map { it.profile }, ui.connected) { if (ui.connected) vm.refreshLostBots(state.bots.map { it.profile }) }
    val cachedRoster = data[BOT_MODE_ROSTER_KEY]
    LaunchedEffect(cachedRoster, ui.connected, state.loaded) { if (!ui.connected && !state.loaded) vm.botMode.showCached(cachedRoster, ui.origin, ui.owner, ui.profile) }
    BotModeDialogs(vm, dialog)
    // Offline too: the saved copy stands until Hermes answers again.
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected) { vm.load("bot-crons", "/api/crons/all", quiet = true) }
    val marksOf = rememberBotRowMarks(state, botSchedules(data), ui.profile, is24Hour)
    CompositionLocalProvider(LocalBotModeDialog provides dialog) {
        LazyColumn(modifier.background(MaterialTheme.colorScheme.surfaceContainer).testTag("bot-mode-sidebar"), contentPadding = PaddingValues(bottom = 16.dp)) {
            item("destinations") { beforeRoster() }
            if (botModeAwaitingList(state) || state.loading && state.bots.isEmpty() && state.spaces.isEmpty()) item { Glass(Modifier.padding(12.dp)) { SettingsSkeletonRows(2) } }
            if (state.error.isNotBlank() && !(ui.tab == "More" && ui.morePage == "Bots")) item {
                Glass(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) { SettingsErrorRow(uiText(state.error), { vm.showBotMode() }, uiText("Open Bot Mode"), retryTestTag = "bot-mode-review") }
            }
            item {
                RosterHeader(uiText("Bots"), end = {
                    IconButton(onClick = { vm.botMode.refresh() }, enabled = !state.loading, modifier = Modifier.testTag("bot-mode-refresh")) { Icon(Icons.Rounded.Refresh, uiText("Refresh Bot Mode")) }
                })
            }
            if (state.bots.isEmpty() && botModeEmptyKnown(state)) item { EmptyState(uiText("No bots yet"), "", ProfilesIcon, action = uiText("Refresh"), onAction = { vm.botMode.refresh() }) }
            items(state.bots, key = { "bot:${it.profile}" }) { bot ->
                TeammateRow(botName(bot, profileRows), bot.profile, botRole(bot, profileRows), state.activeBot?.profile == bot.profile,
                    botActions(vm, bot, vm.canDeleteProfile(bot.profile), dialog), "bot-row-${bot.profile}",
                    marks = marksOf(bot.profile), cutOff = botCutOff(ui, bot.profile)) { vm.openBot(bot) }
            }
            item { RosterHeader(uiText("Shared spaces")) }
            vanishedDraftRows(state, "sidebar-space-draft", vm::openBotSpace)
            items(state.spaces.filterNot { it.id in state.vanishedDrafts }, key = { "space:${it.id}" }) { space ->
                GroupRow(vm, space, profileRows, state, you, is24Hour, dialog, "bot-space-${space.id}", isOpen = state.activeBot == null && state.selectedSpace == space.id)
            }
            if (state.spaces.isEmpty() && state.vanishedDrafts.isEmpty() && botModeEmptyKnown(state)) item { Text(uiText("No shared spaces yet"), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall) }
        }
    }
}

@Composable private fun GroupRow(vm: BeaconViewModel, space: BotModeSpace, profileRows: List<JSONObject>, state: NativeBotModeState, you: String, is24Hour: Boolean, dialog: MutableState<String>, tag: String, isOpen: Boolean) {
    val name = { profile: String -> profileDisplayName(profile, profileRows) }
    val botCount = uiText("{0} bots")
    SpaceListRow(space.name, space.members.map { name(it) to it }, spacePreview(space, name, you, botCount), chatListTime(space.updatedAt * 1000, locale = uiLocale(), is24Hour = is24Hour), isOpen,
        spaceActions(vm, space, state.canRename, state.canDelete, dialog), tag) { vm.openBotSpace(space.id) }
}

@Composable fun NativeBotModeScreen(vm: BeaconViewModel) {
    val controller = vm.botMode
    val state by controller.state.collectAsState()
    val chat = vm.pickerChat()
    val owner by vm.ui.collectAsState()
    val data by vm.data.collectAsState()
    val profileCatalog = data["navigation-profiles"]
    val profileRows = namedProfiles(vm, profileCatalog?.rows("profiles").orEmpty())
    LaunchedEffect(owner.origin, owner.owner, owner.connected) { if (owner.connected) vm.ensureLoaded("navigation-profiles", "/api/profiles") }
    val back = botModeBack(state, owner.botModeSwitching)
    BackHandler(!owner.showSessions || LocalPersistentNavigation.current) { when (back) { BotModeBack.Home -> vm.showBotMode(); BotModeBack.LeaveMode -> vm.toggleBotMode(); BotModeBack.None -> Unit } }
    val cachedRoster = data[BOT_MODE_ROSTER_KEY]
    LaunchedEffect(cachedRoster, owner.connected, state.loaded) { if (!owner.connected && !state.loaded) controller.showCached(cachedRoster, owner.origin, owner.owner, owner.profile) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(controller, lifecycle, state.selectedSpace, state.activeBot, state.draftOnly, owner.connected) {
        if (state.draftOnly) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            controller.refresh(silent = true)
            while (state.selectedSpace.isNotBlank() && state.activeBot == null) { delay(botModePollMillis(controller.state.value.working)); controller.refresh(silent = true) }
        }
    }
    val bot = state.activeBot ?: state.openingBot
    if (bot != null) {
        val botName = botName(bot, profileRows)
        if (state.activeBot != null && chat.sessionId == state.sessionId) ChatScreen(vm, titleOverride = joinDots(botName, uiText("Bot Chat")))
        else Column(Modifier.fillMaxSize()) {
            Header(joinDots(botName, uiText("Bot Chat")), menu = LocalOpenNavigationMenu.current)
            if (state.loading) {
                val opening = uiText("Opening Bot Chat…")
                Glass(Modifier.padding(SettingsPagePadding).semantics { contentDescription = opening }) { SettingsSkeletonRows(2) }
            } else {
                Glass(Modifier.padding(SettingsPagePadding)) { SettingsErrorRow(if (state.error.isBlank()) uiText("This Bot Chat could not be opened.") else uiText(state.error), { controller.openBot(bot) }, uiText("Retry"), retryTestTag = "bot-chat-retry") }
            }
        }
        return
    }
    val shared = state.selectedSpace.isNotBlank()
    val spaceName = state.spaces.firstOrNull { !state.draftOnly && it.id == state.selectedSpace }?.name ?: uiText("Shared space")
    var menu by remember(owner.origin, owner.owner, owner.profile, state.selectedSpace) { mutableStateOf(false) }
    val dialog = rememberSaveable(owner.origin, owner.owner) { mutableStateOf("") }
    // Up next and the bots' run chips read every profile's schedules (row 370); this profile's own list stands in until they answer.
    LaunchedEffect(owner.origin, owner.owner, owner.profile, owner.connected, shared) {
        if (shared) return@LaunchedEffect
        vm.ensureLoaded("crons", "/api/crons")
        vm.load("bot-crons", "/api/crons/all", quiet = true)
    }
    BotModeDialogs(vm, dialog)
    val headerActions: @Composable RowScope.() -> Unit = {
        if (shared && !state.draftOnly) Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.size(48.dp)) { Icon(Icons.Rounded.MoreVert, uiText("Shared-space actions")) }
            GlassDropdownMenu(menu, { menu = false }) {
                DropdownMenuItem({ Text(uiText("Edit shared space")) }, onClick = { menu = false; dialog.value = "renameSpace:${state.selectedSpace}" })
                HorizontalDivider()
                DropdownMenuItem({ Text(uiText(if (state.canDelete) "Delete shared space" else "Can't delete"), color = MaterialTheme.colorScheme.error) }, onClick = { menu = false; dialog.value = "deleteSpace:${state.selectedSpace}" }, enabled = !state.loading && state.canDelete)
            }
        } else if (!shared) {
            // The way back to normal chats, in plain sight: the drawer's Bots tile is the same switch, but nothing there says so.
            TextButton(onClick = { vm.toggleBotMode() }, enabled = !owner.botModeSwitching, modifier = Modifier.heightIn(min = 48.dp).testTag("bot-mode-leave")) {
                Icon(Icons.Rounded.ChatBubbleOutline, null, Modifier.size(18.dp)); Spacer(Modifier.width(6.dp)); Text(uiText("Chats"))
            }
            IconButton(onClick = { controller.refresh() }, enabled = !state.loading, modifier = Modifier.size(48.dp).testTag("bot-mode-home-refresh")) { Icon(Icons.Rounded.Refresh, uiText("Refresh Bot Mode")) }
        }
    }
    Box(Modifier.fillMaxSize().imePadding().testTag(if (shared) "bot-mode-shared" else "bot-mode-home")) {
    Column(Modifier.fillMaxSize()) {
        if (shared) SharedSpaceHeader(spaceName, state, profileRows, LocalOpenNavigationMenu.current, headerActions)
        else Header(uiText("Bot Mode"), menu = LocalOpenNavigationMenu.current,
            glyphDestination = "Bots", titleMaxLines = 2, actions = headerActions)
        // Roster or room already shown: a thin bar while it refreshes; the skeleton is for the first read only.
        if (state.loading && !state.draftOnly && (shared && state.events.isEmpty() || !shared && state.bots.isNotEmpty())) GoldThread(true, Modifier.fillMaxWidth())
        if (!state.draftOnly && state.error.isNotBlank()) {
            Glass(Modifier.padding(horizontal = SettingsPagePadding, vertical = 4.dp)) { ReadErrorRow(state.error, { controller.refresh() }, "bot-mode-retry") }
        }
        if (state.draftOnly) VanishedSpaceDraft(state.draft, controller::discardVanishedDraft)
        else if (shared) SharedSpaceChat(if (vm.client == null) state.copy(loading = true, actions = emptyList()) else state, profileRows, controller::draft, { controller.state.value.draft }, controller::send, controller::action, { vm.more("Profiles") }) { text, eventId ->
            Markdown(text, vm, origin = null, documentKey = "room:${state.selectedSpace}:$eventId")
        }
        else key(owner.origin, owner.owner, owner.profile) { BotModeHome(vm, state, profileRows, botSchedules(data), owner.profile, owner.botModeSwitching, dialog, Modifier.weight(1f)) }
    }
        if (!shared) BeaconCreateFab(
            label = uiText("Create"),
            onClick = { controller.home(); controller.startNewChat(); dialog.value = "newChat:" },
            actions = listOf(
                BeaconCreateAction(uiText("New bot"), { dialog.value = "newBot:" }, "bot-mode-new-bot", enabled = !owner.botModeSwitching),
                BeaconCreateAction(uiText("New space"), { controller.startNewChat(); dialog.value = "newChat:" }, "bot-mode-new-chat", enabled = !owner.botModeSwitching),
            ),
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
            testTag = "bot-mode-create",
            enabled = !owner.botModeSwitching,
        )
    }
}

private fun LazyListScope.vanishedDraftRows(state: NativeBotModeState, tag: String, onOpen: (String) -> Unit) {
    items(state.vanishedDrafts.toList(), key = { "$tag:$it" }) { id ->
        SettingsNavRow(uiText("Your draft"), { onOpen(id) }, testTag = "$tag:$id")
    }
}

private fun botSchedules(data: Map<String, JSONObject>): JSONObject? = data["bot-crons"]?.takeIf { it.has("jobs") } ?: data["crons"]

/**
 * The Bot Mode home screen: the shared create button opens New bot or New space, then the team (bots, each with its role and a real status, and suggested roles
 * while the team is small) and what it does (the next scheduled runs, the shared spaces). Wide, the team is the left list and the rest the
 * right one; narrow, they follow each other. [crons] is Schedules' own list for this profile, [profile] the one it was read for.
 */
@Composable private fun BotModeHome(
    vm: BeaconViewModel, state: NativeBotModeState, profileRows: List<JSONObject>, crons: JSONObject?, profile: String, switching: Boolean,
    dialog: MutableState<String>, modifier: Modifier,
) {
    val controller = vm.botMode
    val is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val locale = uiLocale()
    val you = uiText("You")
    val marksOf = rememberBotRowMarks(state, crons, profile, is24Hour)
    val starters = suggestedRolesOffered(suggestedRoleCatalog(), state.bots.map { it.profile } + profileRows.map { it.string("name") }, state.bots.size)
    val untitled = uiText("Untitled schedule")
    val upNext = remember(crons, profile, untitled) {
        if (crons == null || crons.optBoolean("cron_unavailable")) emptyList() else upNextRuns(crons.rows("jobs"), profile, untitled)
    }
    val dueNow = uiText("Due now")
    val inMinutes = uiText("in {0} min")
    val inHours = uiText("in {0} h")
    val clockPattern = nativeClockPattern(locale, is24Hour)
    // A minute at a time while the roster is open, so "in 20 min" and today's run chip move with the clock (row 365).
    val now = rememberNowEvery()
    val loading = botModeAwaitingList(state) || state.loading && state.bots.isEmpty()
    val empty = state.bots.isEmpty() && botModeEmptyKnown(state)
    val suggested = starters.isNotEmpty() && (state.bots.isNotEmpty() || botModeEmptyKnown(state))
    val team: LazyListScope.() -> Unit = {
        item("bots") { RosterHeader(uiText("Bots")) }
        if (loading) item("loading") { Glass(Modifier.padding(horizontal = SettingsPagePadding, vertical = 8.dp)) { SettingsSkeletonRows(3) } }
        if (empty) item("no-bots") {
            BeaconEmpty(
                title = uiText("No bots yet"), action = uiText("Refresh"), onAction = { controller.refresh() },
                ghost = {
                    Row(Modifier.fillMaxWidth().heightIn(min = 72.dp).padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        ChatAvatar(uiText("Research bot"), "bot-empty-ghost", size = 48.dp)
                        Spacer(Modifier.width(12.dp))
                        Text(uiText("Research bot"), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, maxLines = 1,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                },
                testTag = "bot-mode-empty",
            )
        }
        items(state.bots, key = { "teammate:${it.profile}" }) { member ->
            val name = botName(member, profileRows)
            TeammateRow(name, member.profile, botRole(member, profileRows), false, botActions(vm, member, vm.canDeleteProfile(member.profile), dialog), "teammate-row:${member.profile}",
                marks = marksOf(member.profile), quick = botGroupQuick(vm, member, name, "teammate-space:${member.profile}", dialog)) { vm.openBot(member) }
        }
        // Not before the first read, and not blinking out while a refresh runs over bots already shown.
        // The home's compact chips keep Up next and the shared spaces on screen; the drawer leaves this choice to the home.
        if (suggested) item("suggested-roles") { SuggestedRolesRow(starters) { dialog.value = "newBot:$it" } }
    }
    val activity: LazyListScope.() -> Unit = {
        if (upNext.isNotEmpty()) item("up-next") {
            Column(Modifier.fillMaxWidth().testTag("bot-mode-up-next")) {
                RosterHeader(uiText("Up next"))
                val clocks = upNext.map { java.text.SimpleDateFormat(clockPattern, locale).format(java.util.Date.from(it.at)) }
                val aways = upNext.map { upNextAway(it.at, now, inMinutes, inHours, dueNow, locale = locale) }
                val timeWidth = rememberAgendaTimeWidth(clocks, aways)
                upNext.forEachIndexed { index, run ->
                    val bot = state.bots.firstOrNull { it.profile == run.profile }
                    UpNextAgendaRow(
                        title = run.title,
                        bot = bot?.let { botName(it, profileRows) } ?: profileDisplayName(run.profile, profileRows),
                        profile = run.profile,
                        clock = clocks[index],
                        away = aways[index],
                        soon = upNextWithinHour(run.at, now),
                        tag = "up-next:${run.id}",
                        timeWidth = timeWidth,
                    ) {
                        vm.openBotSchedule(run.profile, run.id)
                    }
                }
            }
        }
        item("spaces") { RosterHeader(uiText("Shared spaces")) }
        if (botModeAwaitingList(state)) item("spaces-loading") { Glass(Modifier.padding(horizontal = SettingsPagePadding, vertical = 8.dp)) { SettingsSkeletonRows(1) } }
        vanishedDraftRows(state, "space-draft", vm::openBotSpace)
        if (state.spaces.isEmpty() && state.vanishedDrafts.isEmpty() && botModeEmptyKnown(state)) item("no-spaces") { EmptyState(uiText("No shared spaces yet"), uiText("Give a team of bots one task in a shared chat."), Icons.Rounded.Forum) }
        items(state.spaces.filterNot { it.id in state.vanishedDrafts }, key = { "overview-space:${it.id}" }) { space ->
            GroupRow(vm, space, profileRows, state, you, is24Hour, dialog, "space-row:${space.id}", isOpen = false)
        }
    }
    val wide = currentWindowClasses().width == WindowWidth.Expanded
    val teamList = rememberLazyListState()
    val activityList = rememberLazyListState()
    val combined = rememberLazyListState()
    var split by rememberSaveable { mutableStateOf(wide) }
    var readingActivity by rememberSaveable { mutableStateOf(false) }
    if (wide) LaunchedEffect(teamList, activityList) {
        snapshotFlow { teamList.isScrollInProgress to activityList.isScrollInProgress }.collect { (left, right) ->
            if (left || right) readingActivity = right
        }
    }
    // The single list starts with the team header, its rows and any loading, empty or suggested row.
    if (wide != split) SideEffect {
        val boundary = 1 + state.bots.size + listOf(loading, empty, suggested).count { it }
        if (wide) {
            val index = combined.firstVisibleItemIndex
            readingActivity = index >= boundary
            if (readingActivity) activityList.requestScrollToItem(index - boundary, combined.firstVisibleItemScrollOffset)
            else teamList.requestScrollToItem(index, combined.firstVisibleItemScrollOffset)
        } else {
            val list = if (readingActivity) activityList else teamList
            combined.requestScrollToItem(list.firstVisibleItemIndex + if (readingActivity) boundary else 0, list.firstVisibleItemScrollOffset)
        }
        split = wide
    }
    Box(modifier.fillMaxWidth()) {
        if (wide) Column(Modifier.widthIn(max = 1120.dp).fillMaxSize().align(Alignment.TopCenter)) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                LazyColumn(Modifier.weight(1f).fillMaxHeight().testTag("bot-mode-home-team"), state = teamList, contentPadding = PaddingValues(bottom = 88.dp), content = team)
                LazyColumn(Modifier.weight(1f).fillMaxHeight().testTag("bot-mode-home-activity"), state = activityList, contentPadding = PaddingValues(bottom = 88.dp), content = activity)
            }
        } else LazyColumn(Modifier.widthIn(max = 720.dp).fillMaxSize().align(Alignment.TopCenter).testTag("bot-mode-home-list"), state = combined, contentPadding = PaddingValues(bottom = 88.dp)) {
            team()
            activity()
        }
    }
}

/** Edit shared space, from the space's own menu or a long press on its row: its name, its bots (fixed once made) and a way to start another. */
@Composable internal fun SpaceEditDialog(id: String, state: NativeBotModeState, members: List<String>, profiles: List<JSONObject>, onRename: (String) -> Unit, onCreateAnother: () -> Unit, onDismiss: () -> Unit) {
    val current = state.spaces.firstOrNull { it.id == id }?.name.orEmpty()
    var draftName by rememberSaveable(id) { mutableStateOf(current) }
    var submitted by remember { mutableStateOf(false) }
    LaunchedEffect(state.loading, state.error, current) { if (submitted && !state.loading && state.error.isBlank() && current == draftName.trim()) { submitted = false; onDismiss() } }
    AlertDialog(onDismissRequest = { if (!state.loading) onDismiss() },
        title = { Text(uiText("Edit shared space")) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(draftName, { draftName = it.take(120) }, label = { Text(uiText("Name")) }, singleLine = true, enabled = !state.loading, modifier = Modifier.testTag("shared-space-name"))
            Text(uiText("Bots"), style = MaterialTheme.typography.titleSmall)
            Text(members.joinToString(", ") { profileDisplayName(it, profiles) })
            TextButton(onCreateAnother, enabled = !state.loading, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Create another space")) }
            if (!state.canRename) Text(uiText("Renaming isn't available for this space."))
            if (state.error.isNotBlank()) Text(uiText(state.error), color = MaterialTheme.colorScheme.error)
        } },
        confirmButton = { TextButton(onClick = { submitted = true; onRename(draftName) }, enabled = !state.loading && state.canRename && draftName.isNotBlank()) { Text(uiText(if (state.loading) "Saving…" else "Save")) } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !state.loading) { Text(uiText("Cancel")) } })
}

/** Members, from a long press on a group: who is in it, with each bot's role. */
@Composable internal fun SpaceMembersDialog(space: BotModeSpace?, bots: List<BotModeBot>, profiles: List<JSONObject>, onDismiss: () -> Unit) {
    if (space == null) { LaunchedEffect(Unit) { onDismiss() }; return }
    AlertDialog(onDismissRequest = onDismiss, title = { Text(space.name) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            space.members.forEach { profile ->
                val name = profileDisplayName(profile, profiles)
                val role = bots.firstOrNull { it.profile == profile }?.let { botRole(it, profiles) }.orEmpty()
                Row(Modifier.testTag("space-member:$profile"), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    ChatAvatar(name, profile, size = 40.dp)
                    Column { Text(name, style = MaterialTheme.typography.titleMedium); if (role.isNotBlank()) Text(role, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        } },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Close")) } })
}

/** Delete shared space: the one confirmation for the space's menu and for a long press on its row. */
@Composable internal fun SpaceDeleteDialog(id: String, state: NativeBotModeState, onDelete: () -> Unit, onDismiss: () -> Unit) {
    val space = state.spaces.firstOrNull { it.id == id }
    // The space left the list: it is deleted.
    LaunchedEffect(space == null) { if (space == null) onDismiss() }
    AlertDialog(onDismissRequest = { if (!state.loading) onDismiss() }, title = { Text(uiText("Delete shared space?")) },
        text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { Text(space?.name.orEmpty(), style = MaterialTheme.typography.titleMedium); Text(uiText("Its bots stop. Your Bot Chats stay.")); if (state.error.isNotBlank()) Text(uiText(state.error), color = MaterialTheme.colorScheme.error) } },
        confirmButton = { TextButton({ onDelete() }, enabled = !state.loading && state.canDelete) { Text(uiText(if (state.loading) "Deleting…" else "Delete space"), color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton({ onDismiss() }, enabled = !state.loading) { Text(uiText("Cancel")) } })
}
