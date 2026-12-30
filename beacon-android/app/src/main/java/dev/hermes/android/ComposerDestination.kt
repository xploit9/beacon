package dev.hermes.android

import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import org.json.JSONObject

internal data class ComposerDestination(
    val scope: Scope? = null,
    val working: Boolean = false,
    val error: String = "",
    val switchingProfile: Boolean = false,
)

internal data class ComposerDefaultFolder(val owner: Scope, val cwd: String, val projectId: String)

/** Every fixed line the destination picker can show through uiText. */
internal val ComposerDestinationStrings = listOf(
    "Reconnect first.",
    "Refresh Projects first.",
    "Link a computer folder first.",
    "Open a new chat first.",
    "Couldn't confirm the folder. Try again.",
    "Remove the files first.",
    "Couldn't switch. Try again.",
)

internal fun destinationProjects(projects: List<JSONObject>, defaultProject: String): List<JSONObject> =
    projects.filter { !it.optBoolean("archived") && it.string("id").isNotBlank() }
        .sortedBy { it.string("id") != defaultProject }
