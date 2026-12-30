@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package dev.hermes.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.restoringHome
import dev.hermes.android.core.*
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.nativeBoardChoices
import dev.hermes.android.updates.AppUpdateUi
import dev.hermes.android.updates.PluginStatus
import dev.hermes.android.updates.UpdatePhase
import kotlinx.coroutines.launch
import org.json.JSONObject

internal data class NavigationRoute(val tab: String, val page: String = "", val tasksTab: String = "")
internal val navigationTiles = listOf("Vault", "Schedules", "Bots", "Kanban", "Settings")
internal fun navigationRoute(destination: String): NavigationRoute = when (destination) {
    "Skills", "Memory", "Vault", "Bots" -> NavigationRoute("More", destination)
    "Cron", "Schedules", "Tasks" -> NavigationRoute("Tasks", tasksTab = "Schedules")
    "Kanban" -> NavigationRoute("Tasks", tasksTab = "Board")
    "Files" -> NavigationRoute("Spaces")
    "Projects" -> NavigationRoute("Projects")
    "Settings" -> NavigationRoute("More")
    "Beacon" -> NavigationRoute("Beacon")
    "Chat" -> NavigationRoute("Chat")
    else -> error("Unknown navigation destination: $destination")
}
/** Bot Mode gives Kanban's slot to the bot's own Memory; Kanban stays in the Tasks Board tab. */
internal fun navigationBotTile(name: String): String = if (name == "Kanban") "Memory" else name
/** The five tiles, slot by slot, in normal chats or in Bot Mode. */
internal fun navigationTilesFor(botMode: Boolean): List<String> = if (botMode) navigationTiles.map(::navigationBotTile) else navigationTiles
/** Whether a tile names the page and Tasks tab that are showing. */
internal fun navigationSelected(tab: String, morePage: String, tasksTab: String, destination: String): Boolean {
    val route = navigationRoute(destination)
    return tab == route.tab && if (route.tab == "Tasks") tasksTab == route.tasksTab else morePage == route.page
}
/** The bot the drawer is on in Bot Mode: the bot whose chat is open, else the bot Bot Mode runs as (the profile it was opened with). */
internal fun botModeCurrentBot(openBot: String?, using: String): String = openBot?.takeIf { it.isNotBlank() } ?: using

/** Every word the drawer's tiles say, for the translation check. */
internal val NavigationStrings = navigationTiles
internal val BotModeNavigationStrings = navigationTilesFor(true)

/**
 * Bot Mode's Memory tile: the notes of the bot the drawer is on ([profile]), whatever page or earlier choice the app was on. The page names
 * that bot (avatar and name), so it always says whose memory it is.
 */
internal fun openBotMemory(vm: BeaconViewModel, profile: String) {
    // more() first puts the app on the Settings area (and drops an older profile choice when it came from another page); the profile follows.
    vm.more("Memory")
    vm.openSettingsProfileTool(profile, "Memory")
}

/** An update waits for the owner: a newer app, or a Hermes plugin that can update, or a download that needs install permission. */
internal fun drawerUpdateReady(state: AppUpdateUi): Boolean = state.supported && when (state.phase) {
    UpdatePhase.NeedsPermission -> true
    UpdatePhase.Available -> state.release != null || state.plugin.status in setOf(PluginStatus.Available, PluginStatus.Restart)
    else -> false
}

@Composable internal fun SidebarNavigation(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val update by vm.app.updates.state.collectAsStateWithLifecycle()
    val updateReady = drawerUpdateReady(update)
    val profileCatalog = data["navigation-profiles"]
    val profileRows = remember(profileCatalog) { profileCatalog?.rows("profiles").orEmpty() }
    val currentProfile = ui.chatProfile.ifBlank { ui.profile }
    val profileName = profileNamer(vm, profileRows)
    val profilesLoading = ui.connected && (profileCatalog == null || profileCatalog.optBoolean("_loading"))
    val currentProfileLabel = if (profilesLoading) uiText("Loading…") else profileName(currentProfile)
    // The two live marks (round 3, row 359): the drain toward the soonest schedule and the count of unfinished board work. Both
    // read the cached lists the screens already load; the ring steps a minute at a time while the drawer is open, so it drains.
    val crons = data["crons"]
    val scheduleJobs = remember(crons) { crons?.rows("jobs").orEmpty() }
    val now = rememberNowEvery()
    val scheduleMark = remember(scheduleJobs, now) { drawerScheduleMark(scheduleJobs, now) }
    val boards = data[KANBAN_BOARDS_KEY]
    val kanbanCount = remember(boards) {
        boards?.let { runCatching { nativeBoardChoices(it).first }.getOrNull() }?.let(::kanbanDrawerCount) ?: 0
    }
    val inboxCount = inboxUnreadCount(data[INBOX_DATA_KEY])
    val live = ui.connected && !ui.restoringHome
    LaunchedEffect(ui.origin, ui.owner, live) { if (live) vm.ensureLoaded("navigation-profiles", "/api/profiles") }
    // One shared inbox page feeds both the badge and Schedules; the drawer asks for it when nothing is stored and when a schedule filed a result since.
    val inboxRuns = remember(crons) { inboxRuns(crons) }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, live, inboxRuns) { if (live) vm.viewModelScope.launch { refreshInbox(vm, force = false) } }
    var profilesOpen by remember(ui.origin, ui.owner, ui.profile) { mutableStateOf(false) }
    if (NewThreadDraft.from == "sidebar") NewThreadDialog(vm, onDismiss = NewThreadDraft::close)
    val openTile: (String) -> Unit = { name ->
        val bot = if (ui.botModeEnabled && name == "Memory") botModeCurrentBot(vm.botMode.state.value.activeBot?.profile, vm.botMode.usingBot()) else ""
        if (bot.isNotBlank()) openBotMemory(vm, bot) else vm.afterHomeRestore { vm.navigate(name) }
    }
    val botMode = ui.botModeEnabled
    // The pill is not shown in Bot Mode: an open profile list must not come back when the mode switches off again.
    LaunchedEffect(botMode) { if (botMode) profilesOpen = false }
    // New bot and New space open the roster's own dialogs; outside the Bot Mode drawer this row hosts them itself.
    val hostedDialog = LocalBotModeDialog.current
    val ownDialog = rememberSaveable { mutableStateOf("") }
    val botDialog = hostedDialog ?: ownDialog
    if (botMode && hostedDialog == null) BotModeDialogs(vm, ownDialog)
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        // The drawer keeps the same header slot, buttons and tile row in both modes.
        Box(Modifier.fillMaxWidth().height(drawerHeaderHeight()).testTag("drawer-header-slot")) {
            Box(Modifier.fillMaxSize().testTag("drawer-mode-header")) {
                if (botMode) {
                    val botState by vm.botMode.state.collectAsStateWithLifecycle()
                    val openSession by vm.openSessionId.collectAsStateWithLifecycle()
                    val chatReplying by vm.openChatStreaming.collectAsStateWithLifecycle()
                    BotModeHeader(working = botModeReplying(botState, openSession, chatReplying))
                } else {
                    var pillWidth by remember { mutableStateOf(0.dp) }
                    val density = LocalDensity.current
                    OutlinedButton(onClick = { profilesOpen = true; vm.load("navigation-profiles", "/api/profiles", force = false) }, modifier = Modifier.fillMaxWidth().height(drawerHeaderHeight()).onSizeChanged { pillWidth = with(density) { it.width.toDp() } }.testTag("navigation-profile")) {
                        // The chats' profile, even while the assistant tab uses its own; the avatar is the one Bot Mode shows for it.
                        ChatAvatar(profileName(currentProfile), currentProfile, size = 32.dp)
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.Start) {
                            Text(currentProfileLabel, style = MaterialTheme.typography.titleMedium.contentDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(uiText("Switch profile"), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(Icons.Rounded.ExpandMore, null)
                    }
                    ProfileSwitcherMenu(
                        expanded = profilesOpen, width = pillWidth, catalog = profileCatalog, profileRows = profileRows, currentProfile = currentProfile,
                        onDismiss = { profilesOpen = false },
                        onChoose = { id -> profilesOpen = false; if (id != currentProfile) vm.afterHomeRestore { vm.chooseProfile(id) } },
                        onRetry = { vm.load("navigation-profiles", "/api/profiles") },
                        onManage = { profilesOpen = false; vm.afterHomeRestore { vm.more("Profiles") } },
                        title = profileName,
                    )
                }
            }
        }
        val primary: @Composable (Modifier) -> Unit = { modifier ->
            if (botMode) DrawerAction(uiText("New bot"), Icons.Rounded.Add, "bot-mode-sidebar-new-bot", modifier, primary = true, enabled = !ui.botModeSwitching) { botDialog.value = "newBot:" }
            else DrawerAction(uiText("New chat"), Icons.Rounded.Add, "navigation-new-chat", modifier, primary = true) { vm.afterHomeRestore { vm.openNewChat() } }
        }
        val secondary: @Composable (Modifier) -> Unit = { modifier ->
            if (botMode) DrawerAction(uiText("New space"), Icons.Rounded.Groups, "bot-mode-sidebar-new-chat", modifier, primary = false, enabled = !ui.botModeSwitching) { vm.botMode.startNewChat(); botDialog.value = "newChat:" }
            else DrawerAction(uiText("New thread"), Icons.Rounded.Forum, "navigation-new-thread", modifier, primary = false) { vm.afterHomeRestore { NewThreadDraft.from = "sidebar" } }
        }
        // Side by side only where every word either button can show stands whole, in both modes, so nothing below them moves.
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val words = listOf("New chat", "New thread", "New bot", "New space").map { uiText(it) }
            val style = MaterialTheme.typography.labelLarge
            val density = LocalDensity.current
            val measurer = rememberTextMeasurer()
            val room = with(density) { ((maxWidth - 8.dp) / 2 - DrawerActionPadding * 2 - 32.dp).toPx() }
            val beside = remember(words, style, density, measurer, room) { words.all { measurer.measure(it, style, maxLines = 1, density = density).size.width <= room } }
            if (beside) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) { primary(Modifier.weight(1f)); secondary(Modifier.weight(1f)) }
            else Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { primary(Modifier.fillMaxWidth()); secondary(Modifier.fillMaxWidth()) }
        }
        if (updateReady) UpdateReadyChip(onClick = { vm.afterHomeRestore { vm.openAppUpdates() } })
        // One row in both modes, so Memory takes Kanban's slot without moving it.
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val names = navigationTilesFor(botMode)
            val labels = names.map { uiText(it) }
            val base = MaterialTheme.typography.labelMedium
            val density = LocalDensity.current
            val measurer = rememberTextMeasurer()
            val locale = LocaleList(uiLocale().toLanguageTag())
            val tileGap = 4.dp
            val tilePadding = 4.dp
            val slotWidth = (maxWidth - tileGap * 4f) / 5
            val labelWidth = with(density) { (slotWidth - tilePadding * 2f).toPx() }.coerceAtLeast(1f)
            val preferred = base.fontSize.value.takeIf(Float::isFinite) ?: 12f
            val floor = with(density) { 10.dp.toSp().value }.coerceAtMost(preferred)
            val oneLine = base.copy(lineBreak = LineBreak.Heading, hyphens = Hyphens.Auto, localeList = locale)
            val labelSp = remember(labels, base, density, measurer, labelWidth, floor, locale) {
                var size = preferred
                while (size > floor && labels.any {
                    measurer.measure(it, oneLine.copy(fontSize = size.sp), maxLines = 1, density = density).size.width > labelWidth
                }) size = (size - 0.5f).coerceAtLeast(floor)
                size
            }
            val labelStyle = remember(base, labelSp, locale) {
                val ratio = labelSp / preferred
                base.copy(fontSize = labelSp.sp,
                    lineHeight = if (base.lineHeight.value.isFinite()) (base.lineHeight.value * ratio).sp else base.lineHeight,
                    letterSpacing = if (base.letterSpacing.value.isFinite()) (base.letterSpacing.value * ratio).sp else base.letterSpacing,
                    textAlign = TextAlign.Center, lineBreak = LineBreak.Heading, hyphens = Hyphens.Auto, localeList = locale)
            }
            val iconSize = minOf(28.dp, 20.dp * density.fontScale)
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min).testTag("navigation-tiles"), horizontalArrangement = Arrangement.spacedBy(tileGap)) {
                // The drawer stays composed while it is shut: behind it the running mark would draw a frame for ever.
                val drawn = ui.showSessions || LocalPersistentNavigation.current
                names.forEachIndexed { index, name ->
                    NavigationTile(name, labels[index], labelStyle, iconSize,
                        active = navigationSelected(ui.tab, ui.morePage, ui.tasksTab, name),
                        updateReady = name == "Settings" && updateReady, onClick = { openTile(name) },
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        scheduleMark = scheduleMark.takeIf { name == "Schedules" && !botMode }?.copy(running = scheduleMark.running && drawn),
                        kanbanCount = kanbanCount.takeIf { name == if (botMode) "Schedules" else "Kanban" } ?: 0,
                        inboxCount = inboxCount.takeIf { name == "Schedules" } ?: 0)
                }
            }
        }
    }
}

private val DrawerActionPadding = 12.dp

/** One of the two buttons at the top of the drawer: the filled [primary] one, or the tonal one beside it. Both keep one size and shape in every mode. */
@Composable private fun DrawerAction(label: String, icon: ImageVector, tag: String, modifier: Modifier, primary: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val content: @Composable RowScope.() -> Unit = {
        Icon(icon, null); Spacer(Modifier.width(8.dp)); Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    val at = modifier.heightIn(min = 48.dp).testTag(tag)
    val padding = PaddingValues(horizontal = DrawerActionPadding, vertical = 8.dp)
    if (primary) Button(onClick = onClick, modifier = at, shape = RoundedCornerShape(BeaconCorners.Card), enabled = enabled, contentPadding = padding, content = content)
    else FilledTonalButton(onClick = onClick, modifier = at, shape = RoundedCornerShape(BeaconCorners.Card), enabled = enabled, contentPadding = padding, content = content)
}

/** One line under the drawer's top controls: an update waits, and a tap opens App updates, where the install is one more tap. */
@Composable internal fun UpdateReadyChip(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val ink = rememberSettingsStatusPalette().ink(SettingsStatus.Attention)
    // The glyph is a graphic (3:1); the chip's word is text, so it draws at 4.5:1.
    val word = rememberSettingsStatusWords().word(SettingsStatus.Attention)
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(BeaconCorners.Card)).background(ink.copy(alpha = SettingsStatusTint))
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp).testTag("navigation-update-ready"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(Icons.Rounded.SystemUpdateAlt, null, Modifier.size(20.dp), tint = ink)
        Text(uiText("Update ready"), Modifier.weight(1f), style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium), color = word, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = ink)
    }
}

/** The small light on the Settings tile while an update waits; [ring] is the tile's own colour, so it reads as a cut-out. */
@Composable private fun UpdateDot(ring: Color, modifier: Modifier = Modifier) {
    val ink = rememberSettingsStatusPalette().ink(SettingsStatus.Attention)
    Box(modifier.size(11.dp).clip(CircleShape).background(ink).border(2.dp, ring, CircleShape).testTag("navigation-settings-update-dot"))
}

@Composable private fun NavigationTile(name: String, labelText: String, labelStyle: TextStyle, iconSize: Dp, active: Boolean, updateReady: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, scheduleMark: DrawerScheduleMark? = null, kanbanCount: Int = 0, inboxCount: Int = 0) {
    val fill = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh
    val waiting = uiText("Update ready")
    val running = uiText("Running")
    val failed = uiText("Failed")
    // TalkBack hears what the tile's marks show: the update, a live or failed run, the count (row 359).
    val said = listOfNotNull(waiting.takeIf { updateReady }, running.takeIf { scheduleMark?.running == true },
        failed.takeIf { scheduleMark?.failed == true }, "$kanbanCount".takeIf { kanbanCount > 0 }).joinToString(", ")
    Surface(
        onClick = onClick,
        modifier = modifier.semantics { role = Role.Button; if (active) selected = true; if (said.isNotEmpty()) stateDescription = said }.testTag("navigation-${name.lowercase()}"),
        shape = RoundedCornerShape(BeaconCorners.Field), color = fill, border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.fillMaxWidth().heightIn(min = 64.dp).fillMaxHeight().padding(horizontal = 4.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterVertically)) {
            Box(Modifier.size(iconSize).testTag("navigation-icon-${name.lowercase()}"), contentAlignment = Alignment.Center) {
                val tint = if (LocalGlassEnabled.current) MaterialTheme.colorScheme.primary else LocalContentColor.current
                val glyphModifier = Modifier.size(iconSize).sharedGlyph(name, SharedGlyphEnd.Tile)
                Spacer(Modifier.sharedGlyphPlace(name))
                if (scheduleMark != null) Box(glyphModifier, contentAlignment = Alignment.Center) {
                    NavigationScheduleMark(scheduleMark, sharedGlyphIcon(name), tint, iconSize = iconSize)
                } else Icon(sharedGlyphIcon(name), null, glyphModifier, tint = tint)
                if (inboxCount > 0) Box(Modifier.align(Alignment.TopStart).offset(x = (-9).dp, y = (-6).dp)) { InboxCountMark(inboxCount, fill) }
                if (kanbanCount > 0) Box(Modifier.align(Alignment.TopEnd).offset(x = 6.dp, y = (-6).dp)) { NavigationCountMark(kanbanCount) }
                if (updateReady) UpdateDot(fill, Modifier.align(Alignment.TopEnd).offset(x = 5.dp, y = (-4).dp))
            }
            Text(text = labelText, Modifier.fillMaxWidth(), style = labelStyle, maxLines = 2, softWrap = true, overflow = TextOverflow.Clip)
        }
    }
}

/** The name every screen gives a profile (row 108): the History chips' own, told apart when two would read the same. */
@Composable internal fun profileNamer(vm: BeaconViewModel, profiles: List<JSONObject>): (String) -> String {
    val preferences by vm.preferences.collectAsStateWithLifecycle()
    // Not LocalAssistantName: inside a chat that is the chat's own profile, and two profiles would read the same.
    return { distinctProfileTitle(it, profiles, preferences.assistantName, preferences.assistantProfile) }
}

/** The profile rows carrying that one name as their display name, so whatever reads a row or [profileDisplayName] says it. */
@Composable internal fun namedProfiles(vm: BeaconViewModel, profiles: List<JSONObject>): List<JSONObject> {
    val name = profileNamer(vm, profiles)
    val names = profiles.map { name(it.string("name")) }
    return remember(profiles, names) { profiles.zip(names) { row, title -> row.shallowCopy().put("display_name", title) } }
}

/**
 * The profile list as a menu as wide as the pill that opens it: letter avatars (the colours Bot Mode shows), the current profile
 * checked, a divider, then Manage profiles. Rows are our own, because a menu item stops at 280dp.
 */
@Composable internal fun ProfileSwitcherMenu(
    expanded: Boolean, width: Dp, catalog: JSONObject?, profileRows: List<JSONObject>, currentProfile: String,
    onDismiss: () -> Unit, onChoose: (String) -> Unit, onRetry: () -> Unit, onManage: () -> Unit,
    title: (String) -> String,
) {
    val loading = catalog == null || catalog.optBoolean("_loading")
    GlassDropdownMenu(expanded = expanded, onDismissRequest = onDismiss, modifier = (if (width > 0.dp) Modifier.width(width) else Modifier).testTag("navigation-profile-menu")) {
        // Opened before the phone knows any profile: Manage profiles stands first until the menu is gone, so the list cannot move it.
        val manageFirst = remember { loading }
        if (manageFirst) { ManageProfilesRow(onManage); MenuDivider() }
        when {
            loading -> {
                val label = uiText("Loading profiles…")
                // Skeleton rows the shape of the profile rows, so the menu does not resize when the list arrives.
                Box(Modifier.fillMaxWidth().widthIn(min = 200.dp).testTag("navigation-profile-loading").semantics { contentDescription = label }) { SettingsSkeletonRows(2) }
            }
            failedAndEmpty(catalog?.string("_error").orEmpty(), catalog?.rows("profiles").orEmpty()) -> MenuRow(Modifier.clickable(role = Role.Button, onClick = onRetry).testTag("navigation-profile-retry")) {
                Icon(Icons.Rounded.Refresh, null, Modifier.size(24.dp))
                Text(uiText("Retry profiles"), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
            }
            else -> catalog?.rows("profiles").orEmpty().forEach { profile ->
                val id = profile.string("name")
                if (id.isNotBlank()) {
                    val current = id == currentProfile
                    val name = title(id)
                    MenuRow(Modifier.selectable(selected = current, role = Role.RadioButton, onClick = { onChoose(id) }).testTag("navigation-profile-option:$id")) {
                        ChatAvatar(name, id, size = 32.dp)
                        Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge.contentDirection(), fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (current) Icon(Icons.Rounded.Check, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
            }
        }
        if (!manageFirst) { MenuDivider(); ManageProfilesRow(onManage) }
    }
}

@Composable private fun MenuDivider() = HorizontalDivider(Modifier.padding(vertical = 4.dp), color = MaterialTheme.colorScheme.outlineVariant)

@Composable private fun ManageProfilesRow(onManage: () -> Unit) = MenuRow(Modifier.clickable(role = Role.Button, onClick = onManage).testTag("navigation-profile-manage")) {
    Box(Modifier.size(32.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainerHighest), contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.Settings, null, Modifier.size(18.dp))
    }
    Text(uiText("Manage profiles"), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
}

@Composable private fun MenuRow(modifier: Modifier, content: @Composable RowScope.() -> Unit) {
    Row(modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp), content = content)
}
