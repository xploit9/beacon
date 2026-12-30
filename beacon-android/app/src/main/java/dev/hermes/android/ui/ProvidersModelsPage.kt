package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.rows
import dev.hermes.android.core.string

/** The Models page: the chat's model, the profile's default, and the providers Hermes counts as set up, from the same saved answer as the model picker. */
@Composable
internal fun ProvidersModelsPageBody(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val chat = vm.pickerChat()
    val target by vm.settingsProfile.collectAsStateWithLifecycle()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val profile = target.ifBlank { ui.profile }
    val own = profile == ui.profile
    val client = vm.settingsProfileClient()?.takeIf { it.scope.profile == profile }
    val online = ui.connected && client != null
    val key = providerModelsKey(profile, ui.profile)
    val record = vm.dataValue(key)
    val groups = record?.rows("groups").orEmpty()
    val loading = key in refreshing
    val failed = online && !loading && (recordError(record).isNotBlank() || record?.has(dev.hermes.android.data.MODEL_READ_FAILED) == true)
    fun read() = vm.loadModelCatalog(profile, refresh = true)
    LaunchedEffect(client, profile, online) { vm.loadModelCatalog(profile) }
    SettingsList(refreshing = loading && groups.isNotEmpty(), testTag = "providers-page") {
        if (own) item(key = "this-chat") {
            SettingsSection(title = uiText("This chat")) {
                SettingsNavRow(uiText("Model"), { openModelPicker(vm) }, icon = Icons.Rounded.AccountCircle,
                    enabled = chat.sessionId.isNotBlank(),
                    value = if (chat.sessionId.isBlank()) uiText("Open a chat first") else chatModelTitle(chat.raw.string("model"), groups).ifBlank { uiText("Profile default") },
                    testTag = "providers-this-chat")
            }
        }
        item(key = "defaults") { SettingsSection(title = uiText("Defaults")) { ProviderDefaultModelRow(vm, profile, online) } }
        item(key = "add-provider") { SettingsSection { SettingsActionRow(uiText(ADD_PROVIDER_PAGE), { vm.more(ADD_PROVIDER_PAGE) }, enabled = online, testTag = "add-provider") } }
        if (online) item(key = "refresh-models") { SettingsSection { SettingsActionRow(uiText("Refresh models"), { read() }, testTag = "providers-refresh-models") } }
        if (!online) item(key = "offline") { SettingsSection { SettingsValueRow(uiText("Reconnect to edit keys")) } }
        if (failed) item(key = "error") { SettingsSection { ReadErrorRow("Couldn't load providers", { read() }) } }
        if (groups.isNotEmpty()) item(key = "providers") {
            SettingsSection(title = uiText("Providers")) {
                groups.forEach { group ->
                    val slug = group.string("provider_id")
                    // Two lines are shown, and a provider can have hundreds.
                    val models = group.rows("models").take(10).joinToString(", ") { modelTitle(it.string("label"), it.string("id")) }.ifBlank { uiText("No models") }
                    SettingsNavRow(group.string("provider").ifBlank { slug }, { vm.more(providerPage(slug)) },
                        value = if (group.optBoolean("is_current")) joinDots(uiText("In use"), models) else models, valueMaxLines = 2, testTag = "provider:$slug")
                }
            }
        }
        else if (online && !failed) item(key = "none") { SettingsSection { if (record == null || loading) SettingsSkeletonRows(3) else SettingsValueRow(uiText("No configured providers")) } }
    }
}
