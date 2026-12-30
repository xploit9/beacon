package dev.hermes.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.rows
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first

/** Rows 462 and 463 from search: Providers & models for the profile in use, with its Default model sheet up for row 463. */
@Composable internal fun ProviderDefaultsRedirect(vm: BeaconViewModel, settingRoute: String) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    LaunchedEffect(ui.profile, vm.client) {
        if (ui.profile.isNotBlank() && vm.client != null) vm.openProviderDefaults(ui.profile, sheet = profileSettingId(settingRoute) == "provider-default-model")
    }
    Box(Modifier.fillMaxSize())
}

/** What the Default model row says: the saved model's name, [notSet] when Hermes says there is none, nothing before it has said. */
internal fun providerDefaultModelLabel(model: String?, notSet: String): String = when {
    model == null -> ""
    model.isBlank() -> notSet
    else -> readableModelName(model)
}

/**
 * Row 463: the one Default model row of [profile]. It names the profile's saved model (the profile page's open copy, else Hermes' profile list)
 * and opens the profile page's own picker sheet, whose pick saves through Hermes' profile-model route. A page that opened the profile for the
 * sheet closes it again when it is left, so Settings › Profiles still opens on its list.
 */
@Composable internal fun ProviderDefaultModelRow(vm: BeaconViewModel, profile: String, online: Boolean) {
    val settings = vm.phoneSettings
    val bots by settings.bots.collectAsStateWithLifecycle()
    val models by settings.botModels.collectAsStateWithLifecycle()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val record = vm.dataValue(providerModelsKey(profile, ui.profile)) ?: vm.settingsProfileClient()?.scope?.takeIf { it.profile == profile }
        ?.let { vm.screens.sameRequest(it, dev.hermes.android.data.MODEL_CATALOG_PATH)?.value }
    val groups = record?.rows("groups").orEmpty()
    val catalog = vm.dataValue("navigation-profiles")
    val bot = bots.selected?.takeIf { it.profile == profile }
    var opened by remember(profile) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun open(edit: Boolean) = scope.launch {
        if (settings.bots.value.selected?.profile != profile) {
            if (settings.bots.value.profiles.none { it.profile == profile }) settings.loadBots()?.join()
            settings.openBot(profile, vm.cachedProfileBot(profile)) ?: return@launch
            opened = true
            settings.bots.first { it.selected?.profile == profile || !it.loading }
        }
        if (edit && settings.bots.value.selected?.profile == profile) { settings.editBot(true); vm.loadModelCatalog(profile) }
    }
    LaunchedEffect(profile, online) {
        if (!online) return@LaunchedEffect
        vm.ensureLoaded("navigation-profiles", "/api/profiles")
        if (vm.takeProviderSheet(profile)) open(edit = true)
    }
    // A saved pick changes the model Hermes' profile list names, so the list is read again. Told by the model itself: a quick save can start and end between two frames.
    val held = bot?.let { it.provider to it.model }
    var listed by remember(profile) { mutableStateOf(held) }
    LaunchedEffect(held) {
        if (held != null && listed != null && held != listed) vm.load("navigation-profiles", "/api/profiles", quiet = true)
        if (held != null) listed = held
    }
    DisposableEffect(profile) { onDispose { vm.clearProviderSheet(profile); if (opened) settings.closeBot() } }
    val saved = bot?.model ?: catalog?.rows("profiles")?.firstOrNull { it.optString("name") == profile }?.let { profileFacts(listOf(it), profile).model }
    SettingsNavRow(uiText("Default model"), { open(edit = true) }, icon = Icons.Rounded.SmartToy,
        value = providerDefaultModelLabel(saved, uiText("Model not set")), enabled = online && !bots.saving, testTag = "providers-default-model")
    if (bots.editing && bot != null) DefaultModelPickerSheet(bot, models, bots.saving, bots.error, settings::botDraft, settings::saveBot,
        settings::pickBotModel, groups = groups, loaded = modelCatalogLoaded(record), onRefresh = { vm.loadModelCatalog(profile, refresh = true) }) { settings.editBot(false) }
}
