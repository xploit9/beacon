package dev.hermes.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp

@Composable internal fun SettingsStatusCard(summaries: Map<String, SettingsRowSummary>, profile: String, model: String, onOpen: (String) -> Unit) {
    val connection = summaries["Connection"]
    val needs = summaries.filterValues { it.status == SettingsStatus.Attention || it.status == SettingsStatus.Error }
    SettingsSection(uiText("Status"), testTag = "settings-status-card") {
        Text(connection?.statusLabel?.takeIf(String::isNotBlank) ?: uiText("Checking"), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleMedium)
        listOf(profile, model).filter(String::isNotBlank).forEach {
            Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodyMedium)
        }
        if (needs.isNotEmpty()) {
            Text(if (needs.size == 1) uiText("1 thing needs you") else uiText("{0} things need you").replace("{0}", needs.size.toString()), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleSmall)
            needs.forEach { (name, summary) -> SettingsNavRow(uiText(settingsLabel(name)).named(), { onOpen(name) }, value = summary.statusLabel, testTag = "settings-need:$name") }
        }
    }
}
