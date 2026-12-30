package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import org.json.JSONObject

internal data class ProjectChatSummary(val count: Int = 0, val latestActivityMs: Long = 0L)

internal fun projectChatWorkspace(project: JSONObject): String =
    project.string("primary_path").ifBlank { project.rows("folders").firstOrNull()?.string("path").orEmpty() }

internal fun projectTreeSummary(tree: JSONObject?, projectId: String): ProjectChatSummary? {
    val node = tree?.optJSONObject("projects")?.optJSONObject(projectId) ?: return null
    if (node.opt("sessionCount") !is Number || node.opt("lastActive") !is Number) return null
    return ProjectChatSummary(node.getInt("sessionCount"), (node.getDouble("lastActive") * 1000).toLong())
}

internal fun projectSummaryLine(summary: ProjectChatSummary, countLabel: String, timeLabel: String): String? = when {
    summary.count <= 0 -> null
    timeLabel.isBlank() -> countLabel
    else -> joinDots(countLabel, timeLabel)
}
