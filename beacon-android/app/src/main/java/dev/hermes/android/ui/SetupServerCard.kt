package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.hermes.android.AppState
import dev.hermes.android.data.HermesReach

internal data class SetupServerCardModel(val headline: String, val status: String, val connected: Boolean)

/** [connected] is null while nothing has asked this Hermes yet: the card then claims neither. */
internal fun setupServerCard(version: String, profileName: String, connected: Boolean?): SetupServerCardModel {
    val version = serverHealthVersion(version)?.trim()?.removePrefix("v")?.take(40).orEmpty()
    val profile = profileName.trim().replace(Regex("\\s+"), " ").take(80)
    val base = if (version.isBlank()) "Hermes" else "Hermes $version"
    val headline = if (profile.isBlank()) base else joinDots(base, profile)
    return SetupServerCardModel(headline, when (connected) { true -> "Connected"; false -> "Offline"; null -> "" }, connected == true)
}

/** Uses the pre-sign-in probe until the signed-in server settings replace it. */
internal fun setupWizardServerCard(state: AppState, serverVersion: String, profileName: String, unreachable: Set<String> = HermesReach.origins.value): SetupServerCardModel {
    val origin = state.setupOrigin.ifBlank { state.origin }
    val signedInHere = state.authenticated && state.origin == origin
    return setupServerCard(
        if (signedInHere && serverVersion.isNotBlank()) serverVersion else state.setupVersion,
        if (signedInHere && profileName.isNotBlank()) profileName else state.setupProfile,
        when {
            origin in unreachable -> false
            signedInHere -> state.connected
            else -> true.takeIf { state.setupReachable }
        },
    )
}

/** One card row, reusable inside the final setup card. */
@Composable internal fun ServerIdentityRow(model: SetupServerCardModel, origin: String, modifier: Modifier = Modifier) {
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsIconTile(Icons.Rounded.Dns)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(model.headline, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (origin.isNotBlank()) Text(origin, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (model.status.isNotEmpty()) SettingsStatusPill(if (model.connected) SettingsStatus.Ok else SettingsStatus.Off, uiText(model.status),
            modifier = Modifier.testTag("setup-server-state"), testTag = "setup-server-status")
    }
}
