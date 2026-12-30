package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.ToggleOn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.string
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.HERMES_SETTING_MANAGED
import dev.hermes.android.data.NativeHermesSettings
import dev.hermes.android.data.NativeHermesSettingsState
import dev.hermes.android.data.PLUGIN_BEHIND_ERROR
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.isActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import java.time.ZoneId

internal enum class NativeHermesSettingPage { Memory, FileBackups, SchedulesTimeZone }

private val NativeHermesSettingPages = mapOf(
    "remember-notes" to NativeHermesSettingPage.Memory,
    "remember-about-you" to NativeHermesSettingPage.Memory,
    "notes-approval" to NativeHermesSettingPage.Memory,
    "skills-approval" to NativeHermesSettingPage.Memory,
    "save-file-versions" to NativeHermesSettingPage.FileBackups,
    "phone-time-zone" to NativeHermesSettingPage.SchedulesTimeZone,
)

internal fun nativeHermesSettingPage(route: String): NativeHermesSettingPage? =
    profileSettingId(route)?.let(NativeHermesSettingPages::get)

/** The page a duplicate profile entry belongs to, or null when the profile route keeps its own destination. */
internal fun canonicalNativeHermesHome(route: String): Pair<String, String>? {
    val page = nativeHermesSettingPage(route) ?: return null
    val home = when (page) {
        NativeHermesSettingPage.Memory -> "Memory"
        NativeHermesSettingPage.FileBackups -> "Session checkpoints"
        NativeHermesSettingPage.SchedulesTimeZone -> return null
    }
    return home to nativeHermesSettingPageTitle(page)
}

internal fun nativeHermesSettingPageTitle(page: NativeHermesSettingPage): String = when (page) {
    NativeHermesSettingPage.Memory -> "Memory"
    NativeHermesSettingPage.FileBackups -> "Earlier versions"
    NativeHermesSettingPage.SchedulesTimeZone -> "Schedules"
}

/** The Schedules offer is only true when Hermes knows its saved zone is blank and the clock it shows really differs from the phone's. */
internal fun phoneTimeZoneOfferVisible(savedTimezone: String?, effectiveTimezone: String?, phoneTimezone: String?): Boolean {
    if (savedTimezone == null || savedTimezone.isNotBlank()) return false
    val effective = effectiveTimezone?.trim().orEmpty()
    val phone = phoneTimezone?.trim().orEmpty()
    if (effective.isEmpty() || phone.isEmpty()) return false
    val shown = runCatching { ZoneId.of(effective) }.getOrNull() ?: return false
    val own = runCatching { ZoneId.of(phone) }.getOrNull() ?: return false
    return shown.rules != own.rules
}

internal fun phoneTimeZoneOfferVisible(state: NativeHermesSettingsState, effectiveTimezone: String?, phoneTimezone: String?): Boolean {
    if (!state.loaded || state.unavailable) return false
    val saved = state.settings.opt("timezone") as? String ?: return false
    return phoneTimeZoneOfferVisible(saved, effectiveTimezone, phoneTimezone)
}

internal class NativeHermesPageSettingsSession(
    val settings: NativeHermesSettings?,
    val state: NativeHermesSettingsState,
)

private val EmptyHermesPageSettings = MutableStateFlow(NativeHermesSettingsState())

@Composable
internal fun rememberNativeHermesSettings(vm: BeaconViewModel, client: BeaconClient?, enabled: Boolean): NativeHermesSettings? {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return remember(vm, client, enabled, lifecycle, scope) {
        if (client != null) NativeHermesSettings(client, vm.screens).apply { refusalPage = {
            val account = vm.client
            val page = vm.ui.value
            val profile = client.scope.profile
            val report: (String, Boolean) -> Boolean = { line, surfaceVisible ->
                val now = vm.ui.value
                val inline = surfaceVisible && enabled && scope.isActive && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                    now.tab == page.tab && now.morePage == page.morePage && now.tasksTab == page.tasksTab && now.profile == page.profile &&
                    vm.settingsProfileClient() === client && client.scope.profile == profile
                if (!inline && account != null) vm.hermesSettingSaveRefused(account, line)
                inline
            }
            report
        } } else null
    }
}

@Composable
internal fun rememberNativeHermesPageSettings(vm: BeaconViewModel, client: BeaconClient?, enabled: Boolean = true): NativeHermesPageSettingsSession {
    val settings = rememberNativeHermesSettings(vm, client, enabled)
    val state by (settings?.state ?: EmptyHermesPageSettings).collectAsStateWithLifecycle()
    LaunchedEffect(settings, client, enabled) {
        if (enabled) settings?.load(force = false)
    }
    return NativeHermesPageSettingsSession(settings, state)
}

@Composable
internal fun NativeProfileSettingPage(vm: BeaconViewModel, route: String) {
    val page = nativeHermesSettingPage(route) ?: return
    val ui by vm.ui.collectAsStateWithLifecycle()
    val target by vm.settingsProfile.collectAsStateWithLifecycle()
    val selecting by vm.settingsProfileSelecting.collectAsStateWithLifecycle()
    val client = vm.settingsProfileClient()
    val clientProfile = client?.scope?.profile
    val savedOnly = vm.client == null && !ui.connected && !ui.loading && !ui.restoringSession &&
        target.isBlank() && vm.restoredScope()?.profile == ui.profile
    var attempted by remember(route, ui.profile) { mutableStateOf(false) }
    LaunchedEffect(route, ui.profile, clientProfile, selecting) {
        if (selecting || attempted || ui.profile.isBlank() || clientProfile == ui.profile || savedOnly) return@LaunchedEffect
        if (vm.client != null) {
            attempted = true
            vm.inspectSettingsProfile(ui.profile)
        }
    }
    val ready = !selecting && (clientProfile == ui.profile || savedOnly)
    if (!ready) {
        rememberPredictiveBackState(true, vm::backFromSettings)
        SettingsPage(
            uiText(nativeHermesSettingPageTitle(page)), onBack = { vm.backFromSettings() },
            refreshing = true, testTag = "profile-setting-loading",
        ) {
            item(key = "loading") { SettingsSection { SettingsSkeletonRows(3) } }
        }
        return
    }
    when (page) {
        NativeHermesSettingPage.Memory -> NativePhonePreferences(vm, "Memory")
        NativeHermesSettingPage.FileBackups -> NativeServerPage(vm, "Session checkpoints", backGesture = true)
        NativeHermesSettingPage.SchedulesTimeZone -> TasksScreen(vm, back = { vm.backFromSettings() })
    }
}

@Composable
private fun NativeHermesSwitchSetting(
    key: String, label: String, checked: Boolean, state: NativeHermesSettingsState,
    onCheckedChange: (Boolean) -> Unit, testTag: String,
) {
    val managed = profileHermesManaged(state)
    val refused = state.errorKey == key && (!managed || state.errorDetail == HERMES_SETTING_MANAGED)
    SettingsSwitchRow(
        uiText(label), checked, onCheckedChange,
        icon = Icons.Rounded.ToggleOn,
        summary = if (managed && !refused) uiText(HERMES_SETTING_MANAGED) else "",
        enabled = state.loaded && !state.unavailable && !managed && !state.busy,
        busy = state.saving == key,
        testTag = testTag,
    )
    if (refused) {
        SettingsDivider()
        SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
    }
}

/** A read that timed out has words and no HTTP status. A refused save names its key and shows at its own row. */
internal fun hermesSettingsReadFailed(state: NativeHermesSettingsState): Boolean = state.errorDetail.isNotBlank() && state.errorKey.isBlank()

/** Why the first read failed, with Retry, else the placeholder. */
@Composable
internal fun NativeHermesSettingsLoading(
    state: NativeHermesSettingsState, rows: Int, onRetry: (() -> Unit)?, retryTestTag: String = "",
) {
    if (!state.loaded) {
        if (hermesSettingsReadFailed(state)) ReadErrorRow(state.errorDetail, onRetry, retryTestTag, saved = false)
        else SettingsSkeletonRows(rows)
    }
}

@Composable
internal fun NativeMemoryPageSettingsContent(
    state: NativeHermesSettingsState,
    onSet: (String, Any?) -> Unit,
    onRetry: (() -> Unit)? = null,
) {
    if (state.unavailable) {
        if (state.errorDetail == PLUGIN_BEHIND_ERROR) SettingsSection(testTag = "memory-page-settings") { PluginBehindRow() }
        return
    }
    SettingsSection(testTag = "memory-page-settings") {
        if (!state.loaded) {
            NativeHermesSettingsLoading(state, 4, onRetry)
            return@SettingsSection
        }
        val rows = listOf(
            Triple("memory.memory_enabled", "Remember notes", "profile-hermes:remember-notes"),
            Triple("memory.user_profile_enabled", "Remember about you", "profile-hermes:remember-about-you"),
            Triple("memory.write_approval", "Ask before saving notes", "profile-hermes:notes-approval"),
            Triple("skills.write_approval", "Ask before changing skills", "profile-hermes:skills-approval"),
        )
        rows.forEachIndexed { index, (key, label, tag) ->
            if (index > 0) SettingsDivider()
            NativeHermesSwitchSetting(key, label, state.settings.optBoolean(key), state, { onSet(key, it) }, tag)
        }
    }
}

@Composable
internal fun NativeMemoryPageSettings(session: NativeHermesPageSettingsSession) {
    val active = session.settings ?: return
    val scope = rememberCoroutineScope()
    val retry: (() -> Unit)? = { scope.profileHermesWrite { active.load(force = false) } }
    NativeMemoryPageSettingsContent(
        session.state,
        onSet = { key, value -> scope.profileHermesWrite { active.set(key, value) } },
        onRetry = retry,
    )
}

@Composable
internal fun NativeFileBackupsSettingsContent(
    state: NativeHermesSettingsState,
    onSet: (String, Any?) -> Unit,
    onRetry: (() -> Unit)? = null,
) {
    if (state.unavailable) {
        if (state.errorDetail == PLUGIN_BEHIND_ERROR) SettingsSection(testTag = "file-backup-setting-section") { PluginBehindRow() }
        return
    }
    SettingsSection(testTag = "file-backup-setting-section") {
        if (!state.loaded) {
            NativeHermesSettingsLoading(state, 1, onRetry)
            return@SettingsSection
        }
        NativeHermesSwitchSetting(
            "checkpoints.enabled", "Save file versions", state.settings.optBoolean("checkpoints.enabled"),
            state, { onSet("checkpoints.enabled", it) }, "profile-hermes:save-file-versions",
        )
    }
}

@Composable
internal fun NativeFileBackupsPageSettings(session: NativeHermesPageSettingsSession) {
    val active = session.settings ?: return
    val scope = rememberCoroutineScope()
    val retry: (() -> Unit)? = { scope.profileHermesWrite { active.load(force = false) } }
    NativeFileBackupsSettingsContent(
        session.state,
        onSet = { key, value -> scope.profileHermesWrite { active.set(key, value) } },
        onRetry = retry,
    )
}

@Composable
internal fun NativeScheduleTimeZoneOfferContent(
    state: NativeHermesSettingsState,
    visible: Boolean,
    onUse: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (!visible) return
    val managed = profileHermesManaged(state)
    SettingsSection(modifier = modifier, testTag = "schedules-time-zone-offer") {
        SettingsActionRow(
            label = uiText("Use this phone's time zone"),
            onClick = onUse,
            icon = Icons.Rounded.Schedule,
            value = if (managed) uiText("Set by your admin") else "",
            enabled = state.loaded && !state.unavailable && !managed && !state.busy,
            busy = state.saving == "timezone",
            testTag = "profile-hermes:phone-time-zone",
        )
        if (!managed && state.errorKey == "timezone") {
            SettingsDivider()
            SettingsErrorRow(uiText(state.errorDetail.ifBlank { "Couldn't save this setting. Try again." }), null, "")
        }
    }
}

@Composable
internal fun NativeScheduleTimeZoneOffer(
    vm: BeaconViewModel,
    session: NativeHermesPageSettingsSession,
    visible: Boolean,
    scope: CoroutineScope,
    modifier: Modifier = Modifier,
) {
    val active = session.settings ?: return
    val phone = remember { runCatching { ZoneId.systemDefault().id }.getOrNull() }
    NativeScheduleTimeZoneOfferContent(
        state = session.state,
        visible = visible,
        onUse = {
            if (phone != null) {
                scope.profileHermesWrite {
                    if (active.set("timezone", phone)) {
                        refreshSchedules(vm)
                        active.load(force = false)
                    }
                }
            }
        },
        modifier = modifier,
    )
}
