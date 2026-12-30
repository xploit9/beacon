package dev.hermes.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.data.SkillHubState
import dev.hermes.android.data.skillHubOfficialKey
import dev.hermes.android.data.skillHubSourcesKey
import dev.hermes.android.data.skillHubUpdatesKey

@Composable
internal fun NativeSkillsHub(
    vm: BeaconViewModel,
    profile: String,
    renderInstructions: @Composable (String) -> Unit,
) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val client = vm.settingsProfileClient()?.takeIf { it.scope.profile == profile }
    val hub = vm.skillHub
    val sourcesRecord = vm.dataValue(skillHubSourcesKey(profile))
    val updatesRecord = vm.dataValue(skillHubUpdatesKey(profile))
    val officialRecord = vm.dataValue(skillHubOfficialKey(profile))
    // The catalogue is long, so it opens with as many rows as the index features.
    var allOfficial by rememberSaveable(profile) { mutableStateOf(false) }
    // One row until it is asked for: the page is about the skills already here.
    var asked by rememberSaveable(profile) { mutableStateOf(false) }
    val rawState by hub.state.collectAsStateWithLifecycle()
    val rawBusy by hub.busy.collectAsStateWithLifecycle()
    val rawFailure by hub.failure.collectAsStateWithLifecycle()
    val rawRemoveFailure by hub.removeFailure.collectAsStateWithLifecycle()
    val binding by hub.binding.collectAsStateWithLifecycle()
    val phoneSkills by vm.phoneSettings.skills.collectAsStateWithLifecycle()
    val expected = hub.bindingFor(profile)
    val ready = binding == expected
    val state = if (ready) rawState else SkillHubState()
    val busy = if (ready) rawBusy else ""
    val failure = if (ready) rawFailure else ""
    val removeFailure = if (ready) rawRemoveFailure else null
    val phoneRemoving = if (ready) phoneSkills.removing else null
    val open = asked || state.preview != null || state.query.isNotBlank() || failure.isNotBlank()
    BackHandler(asked) {
        if (state.preview != null) {
            // B1: like its Close row, Back cannot drop a preview while an action (a removal) runs.
            if (busy.isBlank()) hub.closePreview()
        } else {
            asked = false
            hub.closeCatalogue()
        }
    }

    LaunchedEffect(sourcesRecord) {
        hub.syncSources(sourcesRecord)
    }
    LaunchedEffect(updatesRecord) {
        hub.syncUpdates(updatesRecord)
    }
    LaunchedEffect(officialRecord) {
        hub.syncOfficial(officialRecord)
    }
    LaunchedEffect(expected, ui.origin, ui.owner, ui.connected) {
        hub.open(profile)
        hub.syncSources(sourcesRecord)
        hub.syncUpdates(updatesRecord)
        hub.syncOfficial(officialRecord)
        if (client != null && ui.connected) hub.refresh(force = false)
    }

    val preview = state.preview
    val online = client != null && ui.connected
    val sourceProblem = recordError(sourcesRecord)
    val updateProblem = recordError(updatesRecord)
    // Offline with nothing read yet there is nothing to search or browse: one line, so the page opens on the owner's own skills.
    if (!online && preview == null && state.featured.isEmpty() && state.results.isEmpty() && state.official.isEmpty()) {
        SettingsSection(title = uiText("Skills hub"), testTag = "skills-hub") {
            SettingsValueRow(uiText("Reconnect to browse"), icon = SkillsIcon, testTag = "skills-hub-offline")
        }
        return
    }
    Column(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalArrangement = Arrangement.spacedBy(SettingsKit.SectionGap),
    ) {
        if (!open) SettingsSection(testTag = "skills-hub") {
            SettingsNavRow(uiText("Skills hub"), { asked = true }, icon = SkillsIcon, value = uiText("Browse"), testTag = "skills-hub-open")
        } else SettingsSection(title = uiText("Skills hub"), testTag = "skills-hub") {
            SettingsSearchField(state.query, hub::query, uiText("Search skills"), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), testTag = "skills-hub-search",
                enabled = ready && online && busy.isBlank(), onSearch = hub::search)
            if (state.query.isNotBlank()) {
                SettingsActionRow(
                    uiText("Search"),
                    hub::search,
                    icon = Icons.Rounded.Search,
                    enabled = ready && online && busy.isBlank(),
                    busy = busy == "search",
                    busyLabel = uiText("Searching"),
                    testTag = "skills-hub-search-submit",
                )
            }
            SettingsActionRow(
                uiText("Refresh"),
                { hub.refresh(force = true) },
                icon = Icons.Rounded.Refresh,
                enabled = ready && online && busy.isBlank(),
                testTag = "skills-hub-refresh",
            )
            if (sourceProblem.isNotBlank() || updateProblem.isNotBlank()) {
                SettingsDivider()
                SettingsErrorRow(
                    uiText("Couldn't load hub"),
                    if (online) ({ hub.refresh(force = true) }) else null,
                    uiText("Retry"),
                    retryTestTag = "skills-hub-retry",
                )
            }
            if (failure.isNotBlank()) {
                SettingsDivider()
                SettingsValueRow(
                    uiText(failure),
                    icon = SkillsIcon,
                    status = SettingsStatus.Error,
                    statusLabel = uiText(failure),
                    testTag = "skills-hub-error",
                )
            }
            if (!online) {
                SettingsDivider()
                SettingsValueRow(
                    uiText("Reconnect to browse"),
                    icon = SkillsIcon,
                    testTag = "skills-hub-offline",
                )
            }
        }
        preview?.let { selected ->
            SettingsSection(title = uiText("Preview"), testTag = "skills-hub-preview") {
                SettingsValueRow(
                    selected.name,
                    icon = SkillsIcon,
                    value = uiText(state.sourceName(selected.source)),
                    testTag = "skills-hub-preview-name",
                )
                if (selected.description.isNotBlank()) {
                    SettingsDivider()
                    SettingsValueRow(
                        selected.description,
                        valueMaxLines = 3,
                        testTag = "skills-hub-preview-description",
                    )
                }
                if (selected.skillMd.isNotBlank()) {
                    SettingsDivider()
                    Column(
                        Modifier.fillMaxWidth().padding(16.dp).testTag("skills-hub-preview-body"),
                    ) {
                        renderInstructions(selected.skillMd)
                    }
                }
                SettingsActionRow(
                    uiText(if (selected.installed) "Installed" else "Install"),
                    hub::install,
                    icon = SkillsIcon,
                    enabled = ready && online && busy.isBlank() && !selected.installed,
                    busy = busy == "install",
                    busyLabel = uiText("Installing"),
                    testTag = "skills-hub-install",
                )
                if (selected.installed) {
                    SettingsDivider()
                    val target = state.installedNames[selected.identifier]?.takeIf { it.isNotBlank() } ?: selected.name
                    val otherRemovingSame = phoneRemoving != null && sameSkillRemoval(phoneRemoving, target)
                    SkillRemoveAction(
                        identity = selected.identifier,
                        enabled = ready && online && busy.isBlank() && phoneRemoving == null,
                        busy = busy == "uninstall" || otherRemovingSame,
                        rowTestTag = "skills-hub-remove",
                        confirmTestTag = "skills-hub-remove-confirm",
                        onRemove = hub::uninstall,
                        error = removeFailure?.takeIf { it.first == selected.identifier }?.second.orEmpty(),
                    )
                }
                SettingsActionRow(
                    uiText("Close"),
                    hub::closePreview,
                    enabled = ready && busy.isBlank(),
                    testTag = "skills-hub-preview-close",
                )
            }
        }
        val browsed = state.featured.ifEmpty { if (allOfficial) state.official else state.official.take(12) }
        val results = state.showsResults || busy == "search"
        val shown = if (results) state.results else browsed
        // A failed read or search doesn't know that there is nothing.
        val failed = sourceProblem.isNotBlank() || updateProblem.isNotBlank() || failure.isNotBlank() || recordError(officialRecord).isNotBlank()
        if (open && (shown.isNotEmpty() || !failed || busy == "search")) SettingsSection(
            title = uiText(if (results) "Results" else "Browse"),
            testTag = "skills-hub-list",
        ) {
            if (shown.isEmpty()) {
                if (!ready || busy == "search") SettingsSkeletonRows(3)
                else SettingsEmpty(
                    uiText(if (results) "No matching skills" else "No hub skills"),
                    Icons.Rounded.Search,
                )
            }
            shown.forEachIndexed { index, entry ->
                if (index > 0) SettingsDivider()
                SettingsNavRow(
                    entry.name,
                    { hub.preview(entry) },
                    icon = SkillsIcon,
                    value = uiText(when {
                        entry.installed -> "Installed"
                        else -> state.sourceName(entry.source)
                    }),
                    enabled = ready && online && busy.isBlank(),
                    testTag = "skills-hub-item:${entry.identifier}",
                )
            }
            if (!results && state.featured.isEmpty() && state.official.size > shown.size) {
                SettingsDivider()
                SettingsActionRow(
                    uiText("Show all ({0})").replace("{0}", "${state.official.size}"),
                    { allOfficial = true },
                    testTag = "skills-hub-all",
                )
            }
        }
        if (state.updates.isNotEmpty()) {
            SettingsSection(title = uiText("Updates"), testTag = "skills-hub-updates") {
                state.updates.forEachIndexed { index, entry ->
                    if (index > 0) SettingsDivider()
                    SettingsValueRow(
                        entry.name,
                        icon = SkillsIcon,
                        value = uiText(state.sourceName(entry.source)),
                        testTag = "skills-hub-update-item:${entry.identifier}",
                    )
                }
                SettingsActionRow(
                    uiText("Update"),
                    hub::updateAll,
                    icon = Icons.Rounded.Refresh,
                    enabled = ready && online && busy.isBlank(),
                    busy = busy == "update",
                    busyLabel = uiText("Updating"),
                    testTag = "skills-hub-update",
                )
            }
        }
    }
}

/** Row 549: the one Remove row and confirmation shared by the catalogue sheet and the skill's own page. */
@Composable
internal fun SkillRemoveAction(
    identity: String,
    enabled: Boolean,
    busy: Boolean,
    rowTestTag: String,
    confirmTestTag: String,
    onRemove: () -> Unit,
    error: String = "",
) {
    var asking by rememberSaveable(identity) { mutableStateOf(false) }
    SettingsDestructiveRow(
        uiText("Remove"),
        { asking = true },
        enabled = enabled && !busy,
        busy = busy,
        busyLabel = uiText("Removing"),
        testTag = rowTestTag,
    )
    if (error.isNotBlank()) SettingsErrorRow(uiText(error), null, "", messageTestTag = "$rowTestTag-error")
    if (asking) SettingsConfirmDialog(
        uiText("Remove this skill?"),
        uiText("Words added to this skill by hand are lost."),
        uiText("Remove"),
        onConfirm = { asking = false; if (!busy) onRemove() },
        onDismiss = { asking = false },
        confirmTestTag = confirmTestTag,
    )
}
