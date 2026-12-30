@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)
package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.data.NativeBotsState
import dev.hermes.android.core.string
import kotlinx.coroutines.delay

/**
 * Profiles: a list of profile rows, and for one profile a hero with its default model, behavior and shortcuts.
 * [approvals] is the profile's approval choice; it sits first in the list and under the hero on a profile, where it applies to that profile.
 */
/** What `/api/profiles` says about one profile that the phone did not read before: whether its gateway runs, how many skills it has, and its default model. */
internal data class ProfileFacts(val gatewayRunning: Boolean?, val skills: Int?, val description: String, val model: String = "")

/** Hermes' own row for [name] (profiles.py:91-101), or nulls where it did not answer: an unknown fact draws nothing. */
internal fun profileFacts(rows: List<org.json.JSONObject>, name: String): ProfileFacts {
    val row = rows.firstOrNull { it.string("name") == name } ?: return ProfileFacts(null, null, "")
    return ProfileFacts(
        gatewayRunning = if (row.has("gateway_running")) row.optBoolean("gateway_running") else null,
        skills = if (row.has("skill_count")) row.optInt("skill_count").coerceAtLeast(0) else null,
        description = row.string("description"),
        model = readableModelName(row.string("model")),
    )
}

/** 389 and idea 82: the default model, then "62 skills" when Hermes counted them, the profile's own description otherwise. */
@Composable internal fun profileSecondLine(facts: ProfileFacts, purpose: String): String = listOf(
    facts.model,
    when {
        // The count goes through the phone's own plural forms: one-versus-other cannot say "3 навыка" or "5 навыков".
        facts.skills != null && facts.skills > 0 -> pluralTextLookup()("{n} skills", facts.skills)
        facts.description.isNotBlank() -> facts.description
        else -> purpose
    },
).filter(String::isNotBlank).joinDots()

/** What a profile's tile draws: its first letter, or "?" when Hermes gave the profile no printable name (its ids always start with one). */
internal fun profileLetter(name: String): String = name.trim().firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?"

/** 389: one profile as a row: the gateway's own dot, its name, and what Hermes says it holds; the active one wears a ring. */
@Composable internal fun ProfileListRow(
    name: String, facts: ProfileFacts, purpose: String, active: Boolean, enabled: Boolean, id: String = name, onOpen: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeightTwoLine)
            .clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onOpen)
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp)
            .testTag("profile-open:$id"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        // Idea 82: the profile's own first letter in the quiet gold tile, so one profile is told from another at a glance.
        // The ring stands on the tile's own edge: with room of its own it pushed the active name out of line with the others.
        Box(if (active) Modifier.border(1.5.dp, scheme.primary.copy(alpha = .75f), androidx.compose.foundation.shape.RoundedCornerShape(SettingsKit.TileSize * .325f)) else Modifier) {
            SettingsIconTile { Text(profileLetter(name), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, color = scheme.primary) }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(name, Modifier.weight(1f, fill = false), style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                facts.gatewayRunning?.let { running ->
                    Box(Modifier.size(6.dp).clip(androidx.compose.foundation.shape.CircleShape)
                        .background(if (running) rememberSettingsStatusPalette().ink(SettingsStatus.Ok) else scheme.outlineVariant)
                        .testTag("profile-gateway:${if (running) "on" else "off"}:$id"))
                }
            }
            val second = profileSecondLine(facts, purpose)
            if (second.isNotBlank()) Text(second, style = MaterialTheme.typography.bodyMedium, color = scheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (active) SettingsStatusPill(SettingsStatus.Ok, uiText("Active"))
    }
}

@Composable fun NativeBotSettings(state: NativeBotsState, onOpen: (String) -> Unit, onBack: () -> Unit,
    onEditModel: () -> Unit, onModelDraft: (String, String) -> Unit, onSaveModel: () -> Unit, onCancel: () -> Unit,
    onSettings: (String, String) -> Unit, onRefresh: () -> Unit, models: List<Pair<String, String>> = emptyList(), onEditDescription: (() -> Unit)? = null, onEditInstructions: (() -> Unit)? = null, profileLabel: (String) -> String = { it },
    onNewProfile: (() -> Unit)? = null, canDelete: (String) -> Boolean = { false }, onDelete: (String) -> Unit = {},
    activeProfile: String = "", approvals: (@Composable () -> Unit)? = null, readOnly: Boolean = false,
    /** 389: the `navigation-profiles` rows `/api/profiles` answered, for the gateway dot and the skill count. */
    profileRows: List<org.json.JSONObject> = emptyList(),
    /** 386: how full this profile's Memory page is, from 80% on, for the ring on the row that opens it; null draws nothing. */
    memoryFill: Float? = null,
    focusDefaultModel: Boolean = false,
    focusVisit: Int = 0,
    onPickModel: ((String, String) -> Unit)? = null,
    hermesModels: (@Composable () -> Unit)? = null,
    hermesMemory: (@Composable () -> Unit)? = null,
    hermesBehavior: (@Composable () -> Unit)? = null,
    hermesMore: (@Composable () -> Unit)? = null,
    focusSetting: String? = null,
    /** Row 467: opens the rename form for a profile Hermes can rename; null offers no Rename row. */
    onRename: ((String) -> Unit)? = null,
    modelGroups: List<org.json.JSONObject> = emptyList(), onModelRefresh: (() -> Unit)? = null, modelCatalogLoaded: Boolean? = true) {
    // The pull-down spinner is only for a pull; a load that starts by itself shows the thin bar over the rows already there.
    var pulled by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    LaunchedEffect(state.loading) { if (!state.loading) pulled = false }
    val opensOnce = rememberOpensOnce(focusVisit, focusDefaultModel, state.selected?.profile)
    LaunchedEffect(focusDefaultModel, state.selected?.profile) { if (focusDefaultModel && state.selected != null && !state.editing && opensOnce(false)) onEditModel() }
    val motionEnabled = rememberNativeMotionEnabled()
    val retry = if (state.editing || state.saving) null else onRefresh
    PullToRefreshBox(isRefreshing = pulled && state.loading, onRefresh = { if (!state.saving && !state.editing) { pulled = true; onRefresh() } }, modifier = Modifier.fillMaxSize()) {
        SettingsList(refreshing = state.loading || state.saving, testTag = "profiles-list", state = listState,
            fab = if (onNewProfile != null && state.selected == null) ({ BeaconCreateFab(uiText("New profile"), onNewProfile, testTag = "new-profile", enabled = !state.loading && !readOnly) }) else null) {
            val bot = state.selected
            if (bot == null) {
                if (approvals != null) item(key = "approvals") { ProfileEntrance(0, motionEnabled) { approvals() } }
                // A page opened for one setting never asks for the list, so it does not call an unread one empty.
                if (focusSetting != "approvals" && (focusSetting == null || state.loading || state.profiles.isNotEmpty() || state.error.isNotBlank())) item(key = "profiles") {
                    ProfileEntrance(1, motionEnabled) {
                        // Not "Profiles": the page header already says that, and a Settings page shows its title once.
                        SettingsSection(title = uiText("Your profiles"), testTag = "profiles-section") {
                            val shown = state.error.isNotBlank() || state.notice.isNotBlank()
                            ProfileFeedback(state, retry)
                            if (state.profiles.isEmpty()) when {
                                state.loading -> SettingsSkeletonRows(3)
                                state.error.isBlank() -> SettingsEmpty(uiText("No profiles"), ProfilesIcon, action = SettingsAction(uiText("Refresh"), onRefresh))
                            }
                            state.profiles.forEachIndexed { index, summary ->
                                if (index > 0 || shown) SettingsDivider()
                                val active = activeProfile.isNotBlank() && summary.profile == activeProfile
                                // 389: Hermes' own facts about the profile settle beside its name, so a stopped gateway is visible here.
                                ProfileListRow(profileLabel(summary.profile), profileFacts(profileRows, summary.profile), summary.purpose, active, !readOnly, id = summary.profile) { onOpen(summary.profile) }
                            }
                        }
                    }
                }
            } else {
                val active = activeProfile.isNotBlank() && bot.profile == activeProfile
                // The description is its own editable row under Behavior, so the hero shows it nowhere else.
                item(key = "hero") {
                    ProfileEntrance(0, motionEnabled) {
                        SettingsStatusHero(status = null, title = profileLabel(bot.profile), line = "", icon = ProfilesIcon,
                            meta = if (active) ({ SettingsStatusPill(SettingsStatus.Ok, uiText("Active")) }) else null, testTag = "profile-hero")
                    }
                }
                if (approvals != null) item(key = "approvals") { ProfileEntrance(1, motionEnabled) { approvals() } }
                // The page the Approvals row opens holds approvals alone; the rest of the profile stands under Profiles.
                if (focusSetting == "approvals") {
                    if (hermesMore != null) item(key = "hermes-more") { ProfileEntrance(2, motionEnabled) { hermesMore() } }
                    return@SettingsList
                }
                item(key = "model") {
                    ProfileEntrance(2, motionEnabled) {
                        SettingsSection(title = uiText("Default model"), testTag = "profile-model-section") {
                            ProfileFeedback(state, retry)
                            if (state.error.isNotBlank() || state.notice.isNotBlank()) SettingsDivider()
                            val modelLabel = bot.model.takeIf(String::isNotBlank)?.let(::readableModelName) ?: uiText("Model not set")
                            SettingsNavRow(uiText("Model"), onEditModel, icon = Icons.Rounded.Memory,
                                value = joinDots(modelLabel, uiText("New chats")), enabled = !readOnly, testTag = "profile-model")
                            // Row 462: Hermes answered this profile's models and there are none, so the next step is a provider for this same profile.
                            if (!state.loading && state.error.isBlank() && models.isEmpty() && !readOnly) {
                                SettingsDivider()
                                SettingsActionRow(uiText("Add a provider"), { onSettings(bot.profile, ADD_PROVIDER_PAGE) }, icon = Icons.Rounded.Add, testTag = "profile-add-provider")
                            }
                        }
                    }
                }
                if (hermesModels != null) item(key = "hermes-models") {
                    ProfileEntrance(3, motionEnabled) { hermesModels() }
                }
                if (hermesMemory != null) item(key = "hermes-memory") {
                    ProfileEntrance(4, motionEnabled) { hermesMemory() }
                }
                item(key = "behavior") {
                    ProfileEntrance(5, motionEnabled) {
                        // Owner, 4 Nov 2026: both are edited here. The instructions are a plain preview that opens the whole text to edit; the chat
                        // renderer drew Beacon's own <!-- markers --> as empty cards.
                        SettingsSection(title = uiText("Behavior"), testTag = "profile-behavior-section") {
                            SettingsNavRow(uiText("Description"), { onEditDescription?.invoke() }, Modifier.settingsLookupTarget(uiText("Write it for me")), icon = Icons.Rounded.Edit, value = bot.description,
                                enabled = onEditDescription != null && !state.saving && !readOnly, testTag = "profile-description")
                            SettingsDivider()
                            SettingsNavRow(uiText("Instructions"), { onEditInstructions?.invoke() }, icon = Icons.Rounded.Description,
                                value = profileInstructionsPreview(bot.soul).ifBlank { uiText("No instructions") },
                                enabled = onEditInstructions != null && !state.saving && !readOnly, testTag = "profile-instructions")
                            hermesBehavior?.invoke()
                        }
                    }
                }
                item(key = "profile-tools") {
                    ProfileEntrance(6, motionEnabled) {
                        // 386: Memory is entered here, so its own ring is worn here: the page's fill from 80%, and nothing when unknown.
                        val memoryRing: (@Composable RowScope.() -> Unit)? = memoryFill?.let { fill -> { MemoryRing(fill) } }
                        SettingsSection(title = uiText("For this profile"), testTag = "profile-tools-section") {
                            SettingsNavRow(uiText("Skills"), { onSettings(bot.profile, "Skills") }, icon = SkillsIcon, minHeight = SettingsKit.RowMinHeight, testTag = "profile-skills")
                            SettingsDivider()
                            SettingsNavRow(uiText("Tools"), { onSettings(bot.profile, "Tools & commands") }, icon = Icons.Rounded.Build, minHeight = SettingsKit.RowMinHeight, testTag = "profile-tools")
                            SettingsDivider()
                            SettingsNavRow(uiText("MCP servers"), { onSettings(bot.profile, "MCP servers") }, icon = Icons.Rounded.Hub, minHeight = SettingsKit.RowMinHeight, testTag = "profile-mcp")
                            SettingsDivider()
                            SettingsNavRow(uiText("Memory"), { onSettings(bot.profile, "Memory") }, icon = MemoryIcon, minHeight = SettingsKit.RowMinHeight, testTag = "profile-memory",
                                trailing = memoryRing)
                            SettingsDivider()
                            SettingsNavRow(uiText("Vault"), { onSettings(bot.profile, "Vault") }, icon = Icons.Rounded.Lock, minHeight = SettingsKit.RowMinHeight, testTag = "profile-vault")
                        }
                    }
                }
                if (hermesMore != null) item(key = "hermes-more") {
                    ProfileEntrance(7, motionEnabled) { hermesMore() }
                }
                val renamable = onRename != null && dev.hermes.android.data.profileRenamable(bot.profile)
                val deletable = canDelete(bot.profile)
                if (renamable || deletable) item(key = "delete") {
                    ProfileEntrance(8, motionEnabled) {
                        SettingsSection(testTag = "profile-delete-section") {
                            if (renamable) SettingsNavRow(uiText("Rename profile"), { onRename?.invoke(bot.profile) }, icon = Icons.Rounded.Edit,
                                value = uiText("Restarts this profile"), enabled = !state.saving && !readOnly, testTag = "profile-rename")
                            if (renamable && deletable) SettingsDivider()
                            if (deletable) SettingsDestructiveRow(uiText("Delete profile"), { onDelete(bot.profile) }, enabled = !state.saving && !readOnly, testTag = "delete-profile:${bot.profile}")
                        }
                    }
                }
            }
        }
    }
    if (state.editing && state.selected != null) DefaultModelPickerSheet(state.selected, models, state.saving, state.error, onModelDraft, onSaveModel,
        onPickModel, groups = modelGroups, onRefresh = onModelRefresh, loaded = modelCatalogLoaded, onCancel = onCancel)
}

/** The first words of a profile's instructions, without Markdown marks or the <!-- markers --> Beacon keeps in the file. */
internal fun profileInstructionsPreview(soul: String): String =
    soul.replace(Regex("<!--.*?-->", RegexOption.DOT_MATCHES_ALL), "\n").lineSequence()
        .map { it.trim().trimStart('#', '>', '-', '*', ' ').trim() }.firstOrNull { it.isNotBlank() }.orEmpty().take(200)

/** The error (with Retry when a reload is safe) and the last saved notice, at the top of the section they are about. */
@Composable private fun ColumnScope.ProfileFeedback(state: NativeBotsState, onRetry: (() -> Unit)?) {
    if (state.error.isNotBlank()) ReadErrorRow(state.error, onRetry, retryTestTag = "profile-retry")
    if (state.notice.isNotBlank()) {
        if (state.error.isNotBlank()) SettingsDivider()
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) { SettingsStatusPill(SettingsStatus.Ok, uiText(state.notice), testTag = "profile-notice") }
    }
}

/** E1: the same chat picker in a sheet. One model tap calls the existing profile-model route; dismissing keeps the stored choice. Providers & models opens it too (row 463). */
@Composable internal fun DefaultModelPickerSheet(
    bot: dev.hermes.android.data.NativeBot, models: List<Pair<String, String>>, saving: Boolean, error: String,
    onModelDraft: (String, String) -> Unit, onSaveModel: () -> Unit, onPickModel: ((String, String) -> Unit)?,
    groups: List<org.json.JSONObject> = emptyList(), onRefresh: (() -> Unit)? = null, loaded: Boolean? = true, onCancel: () -> Unit,
) {
    var query by remember(bot.profile) { mutableStateOf("") }
    val catalog = groups.ifEmpty { remember(models) { profileModelCatalogFromOptions(models) } }
    ModalBottomSheet(onDismissRequest = onCancel, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.88f).testTag("profile-model-sheet")) {
            Text(uiText("Default model"), Modifier.padding(horizontal = 20.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
            if (onRefresh != null) SettingsActionRow(uiText("Refresh models"), onRefresh)
            if (error.isNotBlank()) SheetSection { SettingsErrorRow(uiText(error), null, "") }
            ModelPickerBody(
                catalogGroups = catalog, selectedProvider = bot.provider, selectedModel = bot.model,
                query = query, onQuery = { query = it }, enabled = !saving, sameAsMain = false,
                loaded = loaded, tagPrefix = "profile-model", onRetry = onRefresh,
                onPick = { provider, model ->
                    if (onPickModel != null) onPickModel(provider, model) else { onModelDraft(provider, model); onSaveModel() }
                },
            )
        }
    }
}

@Composable private fun ProfileEntrance(index: Int, motionEnabled: Boolean, content: @Composable () -> Unit) {
    var entered by remember(index) { mutableStateOf(!motionEnabled) }
    LaunchedEffect(index) {
        delay((index * 55L).coerceAtMost(275L))
        entered = true
    }
    val progress by animateFloatAsState(if (entered) 1f else 0f, animationSpec = tween(BeaconMotion.Standard), label = "profile-entry-$index")
    Box(Modifier.graphicsLayer { alpha = .65f + .35f * progress; translationY = (1f - progress) * 10.dp.toPx() }) { content() }
}
