package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.updates.PluginFeature
import dev.hermes.android.updates.PluginFeatureGate
import dev.hermes.android.updates.pluginFeatureGate
import dev.hermes.android.updates.pluginVersionAccount

@Composable
internal fun observePluginFeature(vm: BeaconViewModel, feature: PluginFeature, connected: Boolean): PluginFeatureGate {
    val client = vm.client
    val reading by vm.app.updates.pluginVersion.collectAsStateWithLifecycle()
    LaunchedEffect(client, connected) {
        if (client != null && connected) vm.app.updates.observePluginVersion(client)
    }
    val account = (client?.scope ?: vm.restoredScope())?.let(::pluginVersionAccount)
    return pluginFeatureGate(feature, account, reading)
}

@Composable
internal fun PluginFeatureNotice(gate: PluginFeatureGate, onUpdate: () -> Unit) {
    if (!gate.blocked) return
    SettingsSection(
        title = uiText(gate.feature.label),
        testTag = "plugin-gate:${gate.feature.key}",
    ) {
        SettingsValueRow(
            uiText("Needs Beacon {0} on Hermes").replace("{0}", gate.feature.minimumVersion),
            icon = Icons.Rounded.SystemUpdate,
            testTag = "plugin-gate-message:${gate.feature.key}",
        )
        SettingsActionRow(
            uiText("Update"),
            onUpdate,
            icon = Icons.Rounded.SystemUpdate,
            testTag = "plugin-gate-update:${gate.feature.key}",
        )
    }
}
