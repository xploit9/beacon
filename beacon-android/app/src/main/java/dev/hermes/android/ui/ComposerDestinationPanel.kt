package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ComposerDestination
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.destinationProjects
import org.json.JSONObject

@Composable
internal fun ComposerDestinationTab(
    profile: String, project: String, state: ComposerDestination, expanded: Boolean, enabled: Boolean, onClick: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().testTag("composer-destination")) {
        TextButton(onClick = onClick, enabled = enabled && !state.working,
            modifier = Modifier.heightIn(min = 48.dp).testTag("composer-destination-open").semantics { selected = expanded }) {
            Text(listOf(profile, project).filter(String::isNotBlank).joinDots(),
                Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Icon(Icons.Rounded.ExpandMore, null, Modifier.padding(start = 4.dp))
        }
        val status = if (state.working) uiText("Working...") else uiText(state.error)
        if (status.isNotBlank()) Text(status, Modifier.padding(horizontal = 14.dp).testTag("composer-destination-status"),
            color = if (state.working) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
            style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun ComposerDestinationPanel(
    vm: BeaconViewModel, profile: String, defaultProject: String, chosenProject: String,
    profiles: JSONObject?, projects: JSONObject?, height: Dp, choose: () -> Unit,
) {
    var showProjects by remember { mutableStateOf(false) }
    var query by remember(showProjects) { mutableStateOf("") }
    val projectRows = projects?.rows("projects").orEmpty()
    val profileRows = profiles?.rows("profiles").orEmpty()
    val title = profileNamer(vm, profileRows)
    val noProject = uiText("No project")
    // One list at the available height keeps search, tabs and results reachable above an open keyboard.
    GlassPanel(Modifier.fillMaxWidth().heightIn(max = height).testTag("composer-destination-panel"), shape = RoundedCornerShape(BeaconCorners.Card)) {
        LazyColumn(Modifier.fillMaxWidth().testTag("composer-destination-list")) {
            item(key = "tabs") {
                Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(!showProjects, { showProjects = false }, { Text(uiText("Profile")) }, Modifier.testTag("destination-profiles"))
                    FilterChip(showProjects, { showProjects = true }, { Text(uiText("Project")) }, Modifier.testTag("destination-projects"))
                }
            }
            item(key = "search") {
                OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("destination-search"),
                    singleLine = true, placeholder = { Text(uiText("Search")) })
            }
            if (showProjects) {
                    if (noProject.contains(query, ignoreCase = true)) item {
                        DestinationRow(noProject, chosenProject.isBlank(), "destination-no-project") {
                            choose(); if (chosenProject.isNotBlank()) vm.chooseComposerProject("")
                        }
                    }
                    items(destinationProjects(projectRows, defaultProject).filter { it.string("name").contains(query.trim(), ignoreCase = true) }) { project ->
                        val id = project.string("id")
                        val name = project.string("name")
                        val label = if (id == defaultProject) joinDots(name, uiText("Default")) else name
                        DestinationRow(label, chosenProject == id, "destination-project:$id") {
                            choose(); if (chosenProject != id) vm.chooseComposerProject(id)
                        }
                    }
                } else {
                    val ids = (listOf(profile) + profileRows.map { it.string("name") }).filter(String::isNotBlank).distinct()
                    items(ids.filter { it.contains(query.trim(), ignoreCase = true) || title(it).contains(query.trim(), ignoreCase = true) }) { id ->
                        DestinationRow(title(id), profile == id, "destination-profile:$id") { choose(); vm.chooseComposerProfile(id) }
                    }
                }
            val error = recordError(if (showProjects) projects else profiles)
            if (error.isNotBlank()) item(key = "retry") { TextButton(vm::loadComposerDestinations) { Text(uiText("Retry")) } }
        }
    }
}

@Composable
private fun DestinationRow(label: String, active: Boolean, tag: String, onClick: () -> Unit) {
    DropdownMenuItem({ Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) }, onClick, modifier = Modifier.testTag(tag).semantics { selected = active },
        trailingIcon = { if (active) Icon(Icons.Rounded.Check, uiText("Selected")) })
}
