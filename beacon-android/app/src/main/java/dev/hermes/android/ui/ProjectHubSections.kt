package dev.hermes.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Checklist
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.KANBAN_BOARDS_KEY
import dev.hermes.android.data.NativeBoardCard
import dev.hermes.android.data.NativeBoardChoice
import dev.hermes.android.data.NativeBoards
import dev.hermes.android.data.appErrorText
import dev.hermes.android.data.boardStatuses
import dev.hermes.android.data.kanbanBoardKey
import dev.hermes.android.data.nativeBoardCards
import dev.hermes.android.data.nativeBoardChoices
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject

/** Row 111: one board and its cards, ready for a project task lookup across every board. */
internal data class ProjectBoardCards(val board: NativeBoardChoice, val cards: List<NativeBoardCard>)
internal data class ProjectTask(val board: String, val card: NativeBoardCard)

/** Tasks a project owns, with the board each came from: explicit project_id matches anywhere, and blank ids inherit their board's scoped project. */
internal fun projectTaskRows(projectId: String, boards: List<ProjectBoardCards>): List<ProjectTask> {
    if (projectId.isBlank()) return emptyList()
    return boards.flatMap { (board, cards) ->
        cards.filter { card -> card.projectId == projectId || card.projectId.isBlank() && board.projectId == projectId }
            .map { ProjectTask(board.slug, it) }
    }.distinctBy { it.card.id }
}

private fun normalizedFolderPath(path: String): String {
    val trimmed = path.trim()
    if (trimmed.isEmpty()) return ""
    val unc = trimmed.startsWith("\\\\") || trimmed.startsWith("//")
    val slashed = trimmed.replace('\\', '/')
    val leading = when {
        unc -> "//"
        slashed.startsWith("/") -> "/"
        else -> ""
    }
    val joined = leading + slashed.trimStart('/').split('/').filter(String::isNotEmpty).joinToString("/")
    return if (unc || joined.matches(Regex("^[A-Za-z]:.*"))) joined.lowercase(java.util.Locale.ROOT) else joined
}

/** [path] is [folder] itself or inside it, compared as folders rather than as text; Windows and UNC paths ignore case. */
internal fun folderContainsPath(folder: String, path: String): Boolean {
    val rawBase = normalizedFolderPath(folder)
    val rawTarget = normalizedFolderPath(path)
    if (rawBase.isEmpty() || rawTarget.isEmpty()) return false
    if (rawBase == "/") return rawTarget.startsWith("/")
    val base = rawBase.trimEnd('/')
    val target = rawTarget.trimEnd('/')
    if (base.isEmpty() || target.isEmpty()) return false
    if (Regex("^[A-Za-z]:$").matches(base)) return target.startsWith("$base/")
    return target == base || target.startsWith("$base/")
}

/** Schedules whose workdir is in one of the project's linked folders. */
internal fun projectSchedules(project: JSONObject, jobs: List<JSONObject>): List<JSONObject> {
    val folders = project.rows("folders").map { it.string("path") }.filter(String::isNotBlank)
    if (folders.isEmpty()) return emptyList()
    return jobs.filter { job ->
        val workdir = job.string("workdir")
        workdir.isNotBlank() && folders.any { folderContainsPath(it, workdir) }
    }
}

/** The project's own Tasks and Schedules, each row opening the existing Hermes screen. */
@Composable internal fun ProjectHubSections(vm: BeaconViewModel, project: JSONObject, repo: NativeBoards?,
    retry: MutableIntState, onTask: (ProjectTask) -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val client = vm.client
    val origin = client?.scope
    val projectId = project.string("id")
    // Show the cached boards while their refresh runs; the network read below replaces them.
    val cachedTasks: List<ProjectTask>? = remember(origin?.key, projectId) {
        if (projectId.isBlank()) emptyList<ProjectTask>() else {
            val choices = vm.data.value[KANBAN_BOARDS_KEY]?.let { runCatching { nativeBoardChoices(it).first }.getOrNull() }.orEmpty()
            val cached = choices.mapNotNull { choice ->
                vm.data.value[kanbanBoardKey(choice.slug)]?.let { document -> runCatching { ProjectBoardCards(choice, nativeBoardCards(document)) }.getOrNull() }
            }
            if (cached.isEmpty()) null else projectTaskRows(projectId, cached)
        }
    }
    var tasks by remember(origin?.key, projectId) { mutableStateOf<List<ProjectTask>?>(cachedTasks) }
    var loadingTasks by remember(origin?.key, projectId) { mutableStateOf(cachedTasks == null) }
    var taskError by remember(origin?.key, projectId) { mutableStateOf("") }
    var taskRetry by retry
    LaunchedEffect(client, origin?.key, projectId, taskRetry) {
        if (repo == null || projectId.isBlank()) return@LaunchedEffect
        if (tasks == null || taskError.isNotBlank()) loadingTasks = true
        taskError = ""
        try {
            val choices = repo.choices().first
            val boards = coroutineScope { choices.map { choice -> async { ProjectBoardCards(choice, repo.read(choice.slug)) } }.awaitAll() }
            tasks = projectTaskRows(projectId, boards)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { taskError = appErrorText(e) }
        finally { loadingTasks = false }
    }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected, client, projectId) {
        if (ui.connected && projectId.isNotBlank()) vm.ensureLoaded("crons", "/api/crons")
    }
    val crons = data["crons"]
    val schedules = remember(project, crons) { projectSchedules(project, crons?.rows("jobs").orEmpty()) }
    val schedulesFailed = failedAndEmpty(crons?.string("_error"), schedules)
    Column(Modifier.fillMaxWidth().testTag("project-hub"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SettingsSection(uiText("Tasks"), testTag = "project-tasks") {
            when {
                failedAndEmpty(taskError, tasks) -> ReadErrorRow(taskError, { taskRetry++ }, "project-tasks-retry", saved = false)
                loadingTasks && tasks.isNullOrEmpty() -> Glass { SettingsSkeletonRows(2) }
                tasks.orEmpty().isEmpty() -> SettingsEmpty(uiText("No tasks in this project"), Icons.Rounded.Checklist)
                else -> tasks.orEmpty().forEachIndexed { index, task ->
                    if (index > 0) SettingsDivider()
                    SettingsActionRow(
                        label = task.card.title.ifBlank { uiText("Task") },
                        onClick = { onTask(task) },
                        icon = Icons.Rounded.Checklist,
                        value = uiText(boardStatuses[task.card.status] ?: task.card.status),
                        testTag = "project-task:${task.card.id}",
                    )
                }
            }
        }
        SettingsSection(uiText("Schedules"), testTag = "project-schedules") {
            when {
                crons == null -> Glass { SettingsSkeletonRows(2) }
                schedulesFailed -> ReadErrorRow(recordError(crons), { vm.load("crons", "/api/crons", quiet = true) }, "project-schedules-retry", saved = false)
                schedules.isEmpty() -> SettingsEmpty(uiText("No schedules in this project"), Icons.Rounded.Schedule)
                else -> schedules.forEachIndexed { index, job ->
                    if (index > 0) SettingsDivider()
                    val whenText = job.optJSONObject("schedule")?.string("display").orEmpty().ifBlank { job.string("schedule_display") }
                    SettingsActionRow(
                        label = job.string("name").ifBlank { uiText("Scheduled job") },
                        onClick = { vm.tab("Tasks") },
                        icon = Icons.Rounded.Schedule,
                        value = whenText,
                        testTag = "project-schedule:${job.string("id")}",
                    )
                }
            }
        }
    }
}
