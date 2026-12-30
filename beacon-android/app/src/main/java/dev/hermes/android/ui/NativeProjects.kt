package dev.hermes.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.historyChatPresence
import dev.hermes.android.core.*
import dev.hermes.android.data.NativeBoards
import dev.hermes.android.data.projectMembershipKey
import dev.hermes.android.data.validGitRepoPath
import kotlinx.coroutines.launch
import org.json.JSONObject

internal fun nativeProjectSessionAllowed(id: String, rowProfile: String, profile: String, allowedIds: Set<String>, archived: Boolean): Boolean =
    id.isNotBlank() && id in allowedIds && (rowProfile.isBlank() || rowProfile == profile) && !archived
internal fun nativeProjectDetailCurrent(requestedId: String, returnedId: String): Boolean = requestedId.isNotBlank() && returnedId == requestedId

/** What a project offers a chat, in the chat's project list. */
internal fun projectFolderSummary(count: Int, none: String = "No folder yet", one: String = "1 linked folder", many: String = "{0} linked folders"): String =
    when (count) { 0 -> none; 1 -> one; else -> many.replace("{0}", "$count") }
/** [projectFolderSummary] in the app's language: [none], [one] and [many] are whole translated phrases, and {0} is the count. */
@Composable private fun folderSummary(count: Int): String = projectFolderSummary(count, uiText("No folder yet"), uiText("1 linked folder"), uiText("{0} linked folders"))

/** The project Hermes files [sessionId] under, from the cached `project-of` read; null when it is in none or not read yet. */
internal fun chatProjectOf(record: JSONObject?, sessionId: String): JSONObject? =
    record?.takeIf { it.string("session_id") == sessionId }?.optJSONObject("project")?.takeIf { it.string("id").isNotBlank() && it.string("name").isNotBlank() }

private const val PROJECT_OPEN_KEY = "projects-open"
private const val PROJECT_OPEN_WINDOW_MS = 10_000L

/** The project a chat asked the Projects tab to open, while that request is fresh; "" otherwise. */
internal fun projectOpenRequest(record: JSONObject?, now: Long): String =
    record?.takeIf { now - it.optLong("at") in 0..PROJECT_OPEN_WINDOW_MS }?.string("id").orEmpty()

/** Opens the Projects tab on [projectId]; the screen reads the request once. */
internal fun openProjectFromChat(vm: BeaconViewModel, projectId: String) {
    vm.storeData(PROJECT_OPEN_KEY, json("id" to projectId, "at" to System.currentTimeMillis()))
    vm.tab("Projects")
}

/** A project rename, delete or folder change can move the open chat in or out of it. */
private fun refreshOpenChatProject(vm: BeaconViewModel) {
    vm.chat.value.sessionId.takeIf(String::isNotBlank)?.let { vm.loadConversationProject(it, quiet = true) }
}

internal fun projectChangePending(vm: BeaconViewModel, id: String, pending: Set<String>): Boolean =
    vm.client?.scope?.session(id)?.let { projectMembershipKey(it) in pending } == true

/** Takes the chat out of [project] by moving it back to the profile's own folder. */
internal fun removeChatFromProject(vm: BeaconViewModel, sessionId: String, project: JSONObject, notice: String) =
    vm.conversationAction(sessionId, "/api/projects/detach", json("id" to project.getString("id")), notice.replace("{0}", project.string("name")))

private fun newProjectForm(onResult: (JSONObject) -> Unit) = ActionForm("New project", "/api/projects/create",
    listOf(Field("name", "Name", required = true), Field("description", "Description", FieldType.MULTILINE)),
    seed = json("request_id" to java.util.UUID.randomUUID().toString()),
    onResult = { onResult(it.getJSONObject("project")) })

internal fun projectChatRows(projectId: String, detailAt: Long, data: Map<String, JSONObject>, rows: List<JSONObject>, history: List<JSONObject>, profile: String): List<JSONObject> {
    val membership = data.asSequence().filter { (key, value) ->
        key.startsWith("project-of:") && key == "project-of:${value.string("session_id")}" && value.has("project") &&
            (value.optBoolean("_project_pending") || value.optLong("_cached_at") > detailAt)
    }.associate { (_, value) -> value.string("session_id") to value.optJSONObject("project")?.string("id").orEmpty() }
    val kept = rows.filter { membership[sessionRowId(it)]?.let { assigned -> assigned == projectId } != false }
    val added = history.filter { row ->
        membership[sessionRowId(row)] == projectId && row.string("profile", profile) == profile && !row.optBoolean("archived")
    }
    // Hermes groups them by folder; he reads them newest first, by the time the row shows.
    val newest = history.associateBy(::sessionRowId)
    return (kept + added).distinctBy(::sessionRowId).sortedByDescending { rowActivityMillis(newest[sessionRowId(it)] ?: it) }
}

internal fun projectTreeChats(tree: JSONObject?, profile: String): List<JSONObject> {
    val allowed = tree?.optJSONArray("sessionIds")?.strings().orEmpty().toSet()
    return (tree?.rows("repos").orEmpty().flatMap { it.rows("groups").flatMap { group -> group.rows("sessions") } } + tree?.rows("previewSessions").orEmpty())
        .filter { nativeProjectSessionAllowed(sessionRowId(it), it.string("profile"), profile, allowed, it.optBoolean("archived")) }
}

private fun LazyListScope.projectSection(key: String? = null, content: @Composable () -> Unit) {
    item(key) { Box(Modifier.padding(bottom = 12.dp)) { content() } }
}

private data class ProjectEditDraft(
    val id: String, val originalName: String, val originalDescription: String, val name: String, val description: String,
    val icon: String = "", val originalIcon: String = "", val color: String = "", val originalColor: String = "",
) : java.io.Serializable {
    val dirty get() = name != originalName || description != originalDescription || icon != originalIcon || color != originalColor
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun NativeProjectsScreen(vm: BeaconViewModel, onBack: (() -> Unit)? = null) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val glances by vm.glances.collectAsStateWithLifecycle()
    val workingChats by vm.workingChats.collectAsStateWithLifecycle()
    // A chat's project name opens this tab on that project.
    val requested = projectOpenRequest(data[PROJECT_OPEN_KEY], System.currentTimeMillis())
    var selected by rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf(requested) }
    LaunchedEffect(requested) { if (requested.isNotBlank()) { selected = requested; vm.storeData(PROJECT_OPEN_KEY, JSONObject()) } }
    var folderPicker by rememberSaveable(ui.origin, ui.owner, ui.profile, selected) { mutableStateOf(false) }
    var changesPath by rememberSaveable(ui.origin, ui.owner, ui.profile, selected) { mutableStateOf("") }
    var menu by remember(selected) { mutableStateOf(false) }
    var editDraft by rememberSaveable { mutableStateOf<ProjectEditDraft?>(null) }
    var discardEdit by rememberSaveable { mutableStateOf(false) }
    var editSaving by remember { mutableStateOf(false) }
    var updatedHeader by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
    val editScope = rememberCoroutineScope()
    // The actions below run outside composition, so their words are looked up here.
    val deleteConsequence = uiText("Its chats and files stay.")
    val removedFrom = uiText("Removed from {0}")
    val you = uiText("You"); val oneMessage = uiText("1 message"); val manyMessages = uiText("{0} messages")
    val is24Hour = android.text.format.DateFormat.is24HourFormat(androidx.compose.ui.platform.LocalContext.current)
    val locale = uiLocale()
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected, vm.client, selected) { vm.loadNativeProjects(selected) }
    BackHandler(selected.isNotBlank()) { selected = "" }
    val key = if (selected.isBlank()) "native-projects" else "native-project:$selected"
    val record = data[key]
    val project = record?.optJSONObject("project")?.takeIf { nativeProjectDetailCurrent(selected, it.string("id")) }
        ?: data.asSequence().filter { it.key.startsWith("project-of:") }.mapNotNull { it.value.optJSONObject("project") }
            .firstOrNull { nativeProjectDetailCurrent(selected, it.string("id")) }
    val tree = record?.optJSONObject("tree")
    val history = ui.sessions
    val profile = ui.profile
    val membership = remember(data) { data.filterKeys { it.startsWith("project-of:") } }
    val detailAt = record?.optLong("_cached_at") ?: 0L
    val listed = remember(tree, profile) { projectTreeChats(tree, profile) }
    val rows = remember(selected, detailAt, membership, listed, history, profile) {
        if (selected.isBlank()) emptyList() else projectChatRows(selected, detailAt, membership, listed, history, profile)
    }
    val known = remember(history) { history.associateBy(::sessionRowId) }
    val headerName = updatedHeader?.takeIf { it.first == selected }?.second ?: project?.string("name") ?: uiText("Projects")
    LaunchedEffect(selected, project?.string("name"), updatedHeader) {
        val override = updatedHeader
        if (override != null && (override.first != selected || project?.string("name") == override.second)) updatedHeader = null
    }
    fun edit(value: JSONObject? = null) {
        val id = value?.string("id").orEmpty()
        if (id.isNotBlank()) {
            val name = value?.string("name").orEmpty()
            val description = value?.string("description").orEmpty()
            val icon = value?.string("icon").orEmpty()
            val color = value?.string("color").orEmpty()
            editDraft = ProjectEditDraft(id, name, description, name, description, icon, icon, color, color)
            return
        }
        vm.openForm(newProjectForm { created -> selected = created.getString("id"); vm.loadNativeProjects(selected) })
    }
    fun requestEditDismiss() {
        if (editSaving) return
        if (editDraft?.dirty == true) discardEdit = true else editDraft = null
    }
    fun saveEdit() {
        val draft = editDraft ?: return
        if (editSaving || !draft.dirty || draft.name.isBlank() || vm.client == null) return
        editSaving = true
        val job = vm.action(
            "/api/projects/update",
            json("id" to draft.id, "name" to draft.name.trim(), "description" to draft.description.trim()).put("icon", draft.icon).put("color", draft.color),
            refresh = false,
            onSuccess = { _, result ->
                val updated = result.getJSONObject("project")
                val id = updated.getString("id")
                updatedHeader = id to updated.getString("name")
                selected = id
                // What he typed while it saved is not on Hermes yet: the editor stays open with it.
                if (editDraft == draft) { editDraft = null; discardEdit = false }
                else editDraft = editDraft?.takeIf { it.id == id }?.copy(
                    originalName = updated.string("name"), originalDescription = updated.string("description"),
                    originalIcon = updated.string("icon"), originalColor = updated.string("color"),
                ) ?: editDraft
                vm.loadNativeProjects(id)
                refreshOpenChatProject(vm)
            },
        )
        editScope.launch {
            job.join()
            editSaving = false
        }
    }
    fun detach(row: JSONObject) {
        // 433: the tap is the decision; the notice that follows carries Undo, and nothing is deleted.
        val id = row.string("session_id", row.string("id"))
        if (vm.client == null) return
        val from = project ?: return
        removeChatFromProject(vm, id, from, removedFrom)
    }
    BackHandler(editDraft != null) {
        if (!editSaving) {
            if (discardEdit) discardEdit = false else requestEditDismiss()
        }
    }
    // The list keeps its place while a project is open, and a project opens at its own top.
    val projectsListState = rememberLazyListState()
    val place = if (selected.isBlank()) projectsListState else key(selected) { rememberLazyListState() }
    val client = vm.client
    val chatIds = remember(rows, project != null) { if (project == null) emptyList() else rows.map(::sessionRowId) }
    LaunchedEffect(client, client?.scope, chatIds) { if (chatIds.isNotEmpty()) vm.refreshLostChats(chatIds) }
    val repo = remember(client, client?.scope?.key) { client?.let { active -> NativeBoards(active) { key, document -> vm.keepScreen(active.scope, key, document) } } }
    val taskRetry = remember(ui.origin, ui.owner, ui.profile, selected) { mutableIntStateOf(0) }
    var detailTask by key(ui.origin, ui.owner, ui.profile, selected) { rememberTaskDetail() }
    detailTask?.let { task -> key(ui.origin, ui.owner, ui.profile, selected, task.board, task.card.id) {
        val preferences by vm.preferences.collectAsStateWithLifecycle()
        val profileRows = data["navigation-profiles"]?.rows("profiles").orEmpty()
        if (repo != null) KanbanTaskDetailDialog(
            repo = repo, board = task.board, card = task.card,
            label = { profile ->
                if (profile.isBlank()) uiText("Unassigned") else profileRows.firstOrNull { it.string("name") == profile }
                    ?.let { distinctProfileTitle(profile, profileRows, LocalAssistantName.current, preferences.assistantProfile) } ?: profile
            },
            onDismiss = { detailTask = null },
            onRefreshBoard = { taskRetry.intValue++ },
        )
    } }
    if (changesPath.isNotBlank() && project != null) {
        val changesFolder = project.rows("folders").firstOrNull { it.string("path") == changesPath }
        if (changesFolder != null) {
            key(ui.origin, ui.owner, ui.profile, selected, changesPath) {
                ChangesScreen(vm, changesPath, projectFolderName(changesFolder), onBack = { changesPath = "" })
            }
            return
        }
        LaunchedEffect(changesPath) { changesPath = "" }
    }
    if (folderPicker && project != null) PcFolderPicker(vm, "Link computer folder", onDismiss = { folderPicker = false }, onChoose = { path ->
        folderPicker = false
        vm.action("/api/projects/folders/add", json("id" to selected, "path" to path), refresh = false, onSuccess = { _, _ -> vm.loadNativeProjects(selected); refreshOpenChatProject(vm) })
    })
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().testTag("projects-screen")) {
        Header(headerName, back = if (selected.isBlank()) onBack else ({ selected = "" }), menu = LocalOpenNavigationMenu.current) {
            if (selected.isNotBlank() && project != null) Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Rounded.MoreVert, uiText("Project actions")) }
                GlassDropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text(uiText("Edit project")) }, onClick = { menu = false; edit(project) })
                    DropdownMenuItem({ Text(uiText("Delete project"), color = MaterialTheme.colorScheme.error) }, onClick = {
                        menu = false
                        vm.openForm(ActionForm("Delete project?", "/api/projects/delete", emptyList(), seed = json("id" to selected),
                            explanation = "${project.string("name")}\n\n$deleteConsequence", actionLabel = "Delete project",
                            onResult = { selected = ""; vm.loadNativeProjects(); refreshOpenChatProject(vm) }, destructive = true))
                    })
                }
            }
        }
        PullToRefreshBox(
            isRefreshing = key in refreshing || record?.optBoolean("_refreshing") == true,
            onRefresh = { vm.loadNativeProjects(selected, force = true) },
            modifier = Modifier.weight(1f).widthIn(max = 720.dp).fillMaxWidth()
                .align(androidx.compose.ui.Alignment.CenterHorizontally),
        ) {
            LazyColumn(Modifier.fillMaxSize().testTag("projects-list"), state = place, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 76.dp)) {
                // A failed refresh says so above the saved list, never in its place.
                val unread = project == null && record?.string("_error").orEmpty().isNotBlank()
                val projects = record?.rows("projects").orEmpty().filterNot { it.optBoolean("archived") }
                if (unread) projectSection { ReadErrorRow(recordError(record), { vm.loadNativeProjects(selected, force = true) }, "projects-retry", saved = projects.isNotEmpty()) { Glass { it() } } }
                when {
                (record == null || record.optBoolean("_loading")) && project == null -> projectSection { Glass(Modifier.testTag("projects-skeleton")) { SettingsSkeletonRows(3) } }
                unread && projects.isEmpty() -> Unit
                selected.isBlank() -> {
                    if (projects.isEmpty()) projectSection {
                        Glass(Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                // An empty page is not a busy one (idea 322): the dust holds still here.
                                BeaconDustMark(56.dp)
                                Text(uiText("Your projects"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                            }
                        }
                    }
                    if (projects.isNotEmpty()) projectSection(key = "project-rows") {
                        val plural = pluralTextLookup()
                        SettingsSection(testTag = "project-list") {
                            projects.forEachIndexed { index, value ->
                                if (index > 0) SettingsDivider()
                                val summary = projectTreeSummary(data["native-project-tree"], value.string("id"))
                                val time = summary?.latestActivityMs?.takeIf { it > 0 }?.let { chatListTime(it, locale = locale, is24Hour = is24Hour) }.orEmpty()
                                val line = summary?.let { projectSummaryLine(it, if (it.count > 0) plural("{n} chats", it.count) else "", time) }
                                    ?: value.string("description").ifBlank { folderSummary(value.rows("folders").size) }
                                ProjectRow(value, { selected = value.getString("id") }, line, "project-row:${value.getString("id")}")
                            }
                        }
                    }
                }
                project == null -> projectSection { EmptyState(uiText("Project not found"), "", action = uiText("All projects"), onAction = { selected = "" }) }
                else -> {
                    if (project.string("description").isNotBlank()) projectSection { Text(project.string("description"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    val workspace = projectChatWorkspace(project)
                    projectSection { SettingsSection { SettingsActionRow(uiText("New chat here"), {
                        vm.newChat(json("project_id" to selected, "workspace" to workspace))
                    }, icon = Icons.Rounded.Add, testTag = "project-new-chat") } }
                    projectSection { SettingsSection(uiText("Linked folders")) {
                        project.rows("folders").forEach { folder ->
                            val path = folder.getString("path")
                            val primary = folder.optBoolean("is_primary")
                            ProjectFolderRow(projectFolderName(folder), path, primary,
                                onOpen = { vm.browsePcFolder(path) },
                                onMakeMain = if (primary) null else ({ vm.action("/api/projects/folders/primary", json("id" to selected, "path" to path), refresh = false, onSuccess = { _, _ -> vm.loadNativeProjects(selected) }) }),
                                onUnlink = {
                                    // 433: nothing is deleted (the files stay on the computer), so the tap is the decision.
                                    vm.action("/api/projects/folders/remove", json("id" to selected, "path" to path), refresh = false,
                                        onSuccess = { _, _ -> vm.loadNativeProjects(selected); refreshOpenChatProject(vm) })
                                })
                            if (validGitRepoPath(path)) SettingsNavRow(uiText("Changes"), { changesPath = path },
                                icon = Icons.Rounded.Code, value = path, testTag = "project-changes:$path")
                            SettingsDivider()
                        }
                        SettingsActionRow(uiText("Link computer folder"), { folderPicker = true }, icon = Icons.Rounded.Add, testTag = "project-link-folder-row")
                    } }
                    item(key = "project-conversations") {
                        if (rows.isEmpty()) SettingsSection(uiText("Chats"), Modifier.padding(bottom = 12.dp), testTag = "project-conversations") {
                            if (failedAndEmpty(record?.string("_error"), rows)) ReadErrorRow(recordError(record), { vm.loadNativeProjects(selected, force = true) }, "project-chats-retry", saved = false)
                            else SettingsEmpty(uiText("No chats yet"), Icons.Rounded.ChatBubbleOutline)
                        } else Text(uiText("Chats"), Modifier.fillMaxWidth().testTag("project-conversations")
                            .padding(start = 4.dp, bottom = SettingsKit.HeaderGap).semantics { heading() },
                            style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    itemsIndexed(rows, key = { _, row -> "project-chat:${sessionRowId(row)}" }, contentType = { _, _ -> "project-chat" }) { index, row ->
                            val translate = uiTextLookup()
                            val sessionId = sessionRowId(row)
                            var actions by remember(sessionId) { mutableStateOf(false) }
                            // The drawer's History row for this chat, when the phone has it, gives the same preview and time.
                            val history = known[sessionId] ?: row
                            val rowProfile = history.string("profile", ui.profile)
                            val activity = rowActivityMillis(history)
                            val preview = chatPreviewLine(history, null, you, oneMessage, manyMessages, translate)
                            val time = activity.takeIf { it > 0 }?.let { chatListTime(it, locale = locale, is24Hour = is24Hour) }.orEmpty()
                            val chatTitle = hermesPromptLine(row.string("title"), translate).ifBlank { uiText("Untitled chat") }
                            val presence = historyChatPresence(workingChats[rowProfile], sessionId, history.string("active_stream_id", row.string("active_stream_id")))
                            val unread = chatUnread(activity, glances.rows["$rowProfile:$sessionId"], glances.base[rowProfile] ?: Long.MAX_VALUE, open = false)
                            // The same row as the drawer's chat list, with the project's own menu beside it.
                            val large = MaterialTheme.shapes.large as? RoundedCornerShape
                            val square = CornerSize(0.dp)
                            val top = if (index == 0) large?.topStart ?: CornerSize(16.dp) else square
                            val last = index == rows.lastIndex
                            val bottom = if (last) large?.bottomEnd ?: CornerSize(16.dp) else square
                            Surface(Modifier.fillMaxWidth().padding(bottom = if (last) 12.dp else 0.dp),
                                shape = RoundedCornerShape(top, top, bottom, bottom), color = nativeGlassFill(MaterialTheme.colorScheme)) {
                                Column {
                                    if (index > 0) SettingsDivider()
                                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                        ChatListRow(sessionId, chatTitle, preview = preview, time = time,
                                            unread = unread, presence = presence,
                                            cutOff = "$rowProfile:$sessionId" in ui.lostChats, modifier = Modifier.weight(1f).combinedClickable(
                                                onLongClick = { actions = true }, onClick = { vm.goToChat(sessionId) }))
                                        Box {
                                            SettingsIconButton(Icons.Rounded.MoreVert, uiText("Actions for {name}").replace("{name}", chatTitle), { actions = true })
                                            GlassDropdownMenu(actions, { actions = false }) { DropdownMenuItem({ Text(uiText("Remove from project")) }, { actions = false; detach(row) }) }
                                        }
                                    }
                                }
                            }
                    }
                    projectSection(key = "project-hub") { ProjectHubSections(vm, project, repo, taskRetry) { detailTask = it } }
                }
                }
            }
        }
    }
    if (selected.isBlank()) BeaconCreateFab(
        label = uiText("New project"),
        onClick = { edit() },
        modifier = Modifier.align(androidx.compose.ui.Alignment.BottomEnd).padding(16.dp),
        testTag = "projects-create",
    )
    }
    if (discardEdit) AlertDialog(
        onDismissRequest = { discardEdit = false },
        title = { Text(uiText("Discard changes?")) },
        text = { Text(uiText("Your unsaved project edits will be lost.")) },
        confirmButton = { TextButton(onClick = { editDraft = null; discardEdit = false }, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(uiText("Discard")) } },
        dismissButton = { TextButton(onClick = { discardEdit = false }) { Text(uiText("Keep editing")) } },
    ) else editDraft?.let { draft ->
        AlertDialog(
            onDismissRequest = ::requestEditDismiss,
            title = { Text(uiText("Edit project")) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    var name by rememberTyped(draft.name)
                    var description by rememberTyped(draft.description)
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it; editDraft = editDraft?.copy(name = it) },
                        label = { Text(uiText("Name")) },
                        supportingText = if (draft.name.isBlank()) ({ Text(uiText("Required")) }) else null,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("project-edit-name"),
                    )
                    OutlinedTextField(
                        value = description,
                        onValueChange = { description = it; editDraft = editDraft?.copy(description = it) },
                        label = { Text(uiText("Description")) },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth().testTag("project-edit-description"),
                    )
                    ProjectAppearancePicker(draft.icon, draft.color,
                        onIcon = { editDraft = editDraft?.copy(icon = it) }, onColor = { editDraft = editDraft?.copy(color = it) })
                    if (vm.client == null) Text(uiText("Reconnect to save this project."), color = MaterialTheme.colorScheme.error)
                    else if (ui.error.isNotBlank()) Text(uiText(ui.error), color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(
                    onClick = ::saveEdit,
                    enabled = draft.name.isNotBlank() && draft.dirty && !editSaving && vm.client != null,
                    modifier = Modifier.testTag("project-edit-save"),
                ) { Text(uiText(if (editSaving) "Saving…" else "Save")) }
            },
            dismissButton = { TextButton(onClick = ::requestEditDismiss, enabled = !editSaving) { Text(uiText("Cancel")) } },
        )
    }
}

/**
 * A project as a list row (row 369): its own icon on the quiet tile, its name with its colour as a 6 dp dot after it (never a tile),
 * and its description or folder count under it. The whole row opens the project.
 */
@Composable private fun ProjectRow(project: JSONObject, onOpen: () -> Unit, value: String, testTag: String) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 72.dp).clickable(role = Role.Button, onClick = onOpen).padding(horizontal = 16.dp, vertical = 12.dp).testTag(testTag),
        verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        ProjectIconTile(project)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(project.string("name").ifBlank { uiText("Project") }, style = MaterialTheme.typography.bodyLarge.contentDirection(),
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                ProjectColorDot(projectColor(project))
            }
            if (value.isNotBlank()) Text(value, style = MaterialTheme.typography.bodyMedium.contentDirection(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
        }
        Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun projectFolderName(folder: JSONObject): String {
    val path = folder.string("path")
    return folder.string("label").ifBlank { path.replace('\\', '/').trimEnd('/').substringAfterLast('/').ifBlank { path } }
}

/** A linked folder by its name, with a Main chip on the main one. Tapping the row shows the path and a way to open it in Files. */
@Composable private fun ProjectFolderRow(name: String, path: String, primary: Boolean, onOpen: () -> Unit, onMakeMain: (() -> Unit)?, onUnlink: () -> Unit) {
    var showPath by rememberSaveable(path) { mutableStateOf(false) }
    var actions by remember(path) { mutableStateOf(false) }
    val reveal = uiText("Show path")
    Column(Modifier.fillMaxWidth().animateContentSize(androidx.compose.animation.core.tween(if (rememberNativeMotionEnabled()) BeaconMotion.Standard else 0)).testTag("project-folder:$name")) {
        Row(Modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeight).clickable(onClickLabel = reveal, role = Role.Button) { showPath = !showPath }.padding(start = 16.dp, top = 4.dp, end = 4.dp, bottom = 4.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SettingsIconTile(Icons.Rounded.Folder)
            BoxWithConstraints(Modifier.weight(1f)) { FileName(name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Medium), wordsWidth = constraints.maxWidth) }
            if (primary) SettingsBadge(uiText("Main"), testTag = "project-folder-main")
            Box {
                SettingsIconButton(Icons.Rounded.MoreVert, uiText("Folder actions"), { actions = true })
                GlassDropdownMenu(actions, { actions = false }) {
                    if (onMakeMain != null) DropdownMenuItem({ Text(uiText("Use as main folder")) }, onClick = { actions = false; onMakeMain() })
                    DropdownMenuItem({ Text(uiText("Unlink folder")) }, onClick = { actions = false; onUnlink() })
                }
            }
        }
        if (showPath) Column(Modifier.padding(start = SettingsKit.DividerStart, end = 16.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            androidx.compose.foundation.text.selection.SelectionContainer { Text(path, Modifier.testTag("project-folder-path"), style = nativeMetadataStyle(), color = MaterialTheme.colorScheme.onSurfaceVariant) }
            TextButton(onClick = onOpen, modifier = Modifier.heightIn(min = 48.dp)) { Icon(Icons.Rounded.FolderOpen, null, Modifier.size(18.dp)); Text(uiText("Open in Files"), Modifier.padding(start = 6.dp)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun PcFolderPicker(vm: BeaconViewModel, title: String, onDismiss: () -> Unit, onChoose: (String) -> Unit) {
    val scope = vm.pcScope()
    val clearPickerNotice = {
        if (scope != null) vm.updateFilesExplorer(FilesExplorerHost.Picker, scope) { it.clearNotice() }
    }
    LaunchedEffect(scope) {
        clearPickerNotice()
    }
    ModalBottomSheet(onDismissRequest = { clearPickerNotice(); onDismiss() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        key(scope?.copy(session = "")?.key.orEmpty()) {
            BeaconScene(Modifier.fillMaxWidth().imePadding().fillMaxHeight(.85f).padding(horizontal = 20.dp)) {
                FilesExplorerBrowser(
                    vm = vm,
                    scope = scope,
                    host = FilesExplorerHost.Picker,
                    loadKey = "project-folder",
                    initialPath = "",
                    title = title,
                    allowFiles = false,
                    onBackHost = onDismiss,
                    footer = { listing ->
                        Box(Modifier.fillMaxWidth()) {
                            Button(
                                onClick = { if (listing != null) { clearPickerNotice(); onChoose(listing.resolvedPath) } },
                                enabled = listing != null,
                                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("project-folders-confirm"),
                            ) { Text(uiText("Use this folder")) }
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun ChatProjectPicker(vm: BeaconViewModel, sessionId: String, onDismiss: () -> Unit) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val form by vm.form.collectAsStateWithLifecycle()
    val pending by vm.conversationPending.collectAsStateWithLifecycle()
    val scope = vm.client?.scope?.session(sessionId)
    val saving = projectChangePending(vm, sessionId, pending)
    var linking by remember(sessionId) { mutableStateOf(false) }
    var createForm by remember(sessionId) { mutableStateOf("") }
    var newProject by remember(scope) { mutableStateOf<JSONObject?>(null) }
    var selectedId by remember(ui.origin, ui.owner, ui.profile, sessionId) { mutableStateOf<String?>(null) }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected, vm.client) { vm.loadNativeProjects() }
    LaunchedEffect(sessionId, ui.connected, vm.client) { vm.loadConversationProject(sessionId, force = false, quiet = true) }
    val filing = data["project-of:$sessionId"]
    val current = chatProjectOf(filing, sessionId)
    val record = data["native-projects"]
    // Read from the latest list each time, so a folder linked just now shows.
    val selected = selectedId?.let { id -> record?.rows("projects")?.firstOrNull { it.string("id") == id }
        ?: newProject?.takeIf { it.string("id") == id } }
    val reconnect = uiText("Reconnect to choose a project.")
    val addedTo = uiText("Added to {0}")
    val removedFrom = uiText("Removed from {0}")
    fun assign(project: JSONObject, path: String, link: Boolean = false) {
        if (saving) return
        if (scope == null) vm.notice(reconnect) else {
            vm.conversationAction(sessionId, "/api/projects/assign", json("id" to project.getString("id"), "path" to path, "link" to link),
                addedTo.replace("{0}", project.string("name")), project = project)
            onDismiss()
        }
    }
    if (form?.id == createForm) return
    ModalBottomSheet(onDismissRequest = onDismiss) {
        DialogEscapeHandler(onDismiss = onDismiss)
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).heightIn(max = 520.dp)) {
            Text(uiText(if (current != null) "Move to project" else "Add to project"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 12.dp).semantics { heading() })
            if (scope == null) Text(reconnect, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(bottom = 12.dp))
            if (current != null) TextButton({
                onDismiss()
                vm.toggleSessions(false)
                openProjectFromChat(vm, current.string("id"))
            }, modifier = Modifier.heightIn(min = 48.dp).testTag("conversation-project-open")) { Icon(Icons.Rounded.FolderOpen, null); Text(uiText("Open") + " " + current.string("name"), Modifier.padding(start = 8.dp)) }
            if (scope != null && current != null) TextButton({
                onDismiss()
                removeChatFromProject(vm, sessionId, current, removedFrom)
            }, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp).testTag("conversation-project-remove")) { Icon(Icons.Rounded.FolderOff, null); Text(uiText("Remove from {0}").replace("{0}", current.string("name")), Modifier.padding(start = 8.dp)) }
            // Open and Remove stand above the list, so the list waits until Hermes has said which project the chat is in.
            if (filing?.has("project") != true) {
                if (filing?.string("_error").isNullOrBlank()) GoldThread(true, Modifier.fillMaxWidth())
                else TextButton({ vm.loadConversationProject(sessionId) }, modifier = Modifier.heightIn(min = 48.dp).testTag("conversation-project-retry")) { Text(uiText("Couldn’t load project. Try again")) }
            } else LazyColumn(Modifier.weight(1f, fill = false)) {
                if (selected == null && scope != null) item {
                    ActionRow(uiText("New project")) {
                        if (!saving) {
                            val create = newProjectForm { created ->
                                newProject = created
                                selectedId = created.getString("id")
                                vm.load("native-projects", "/api/projects", force = true, quiet = true)
                            }
                            createForm = create.id
                            vm.openForm(create)
                        }
                    }
                }
                if (selected == null && (record == null || record.optBoolean("_loading"))) item { GoldThread(true, Modifier.fillMaxWidth()) }
                else if (selected == null && failedAndEmpty(record?.string("_error"), record?.rows("projects")?.filterNot { it.optBoolean("archived") })) item { Text(uiText(recordError(record)), color = MaterialTheme.colorScheme.error); TextButton(onClick = { vm.loadNativeProjects(force = true) }, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Retry")) } }
                else if (selected == null) {
                    val projects = record?.rows("projects").orEmpty().filterNot { it.optBoolean("archived") }
                    if (projects.isEmpty()) item { Text(uiText("No projects yet")) }
                    items(projects, key = { it.getString("id") }) { project ->
                        val here = project.string("id") == current?.string("id")
                        val folderCount = project.rows("folders").size
                        // A row that moves the chat at once has no chevron; only one that opens a folder list does.
                        ActionRow(project.string("name"), if (here) uiText("Current project") else folderSummary(folderCount), icon = if (here || folderCount == 1) null else Icons.AutoMirrored.Rounded.KeyboardArrowRight) {
                            // The chat is already here; one folder: nothing to choose, so the chat moves there at once.
                            if (here) onDismiss()
                            else project.rows("folders").singleOrNull()?.let { assign(project, it.getString("path")) } ?: run { selectedId = project.getString("id") }
                        }
                    }
                } else {
                    item { TextButton(onClick = { selectedId = null }, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("All projects")) } }
                    val folders = selected.rows("folders")
                    if (folders.isEmpty()) {
                        item {
                            Button(onClick = { linking = true }, enabled = scope != null && !saving, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("project-link-folder")) {
                                Icon(Icons.Rounded.CreateNewFolder, null); Text(uiText("Link a computer folder"), Modifier.padding(start = 8.dp))
                            }
                        }
                    }
                    items(if (scope == null) emptyList() else folders, key = ::fileRowKey) { folder ->
                        ActionRow(folder.string("label").ifBlank { folder.getString("path") }, if (folder.optBoolean("is_primary")) uiText("Main folder") else "", icon = null) { assign(selected, folder.getString("path")) }
                    }
                }
            }
            TextButton(onClick = { onDismiss(); vm.tab("Projects") }, modifier = Modifier.padding(vertical = 12.dp).heightIn(min = 48.dp)) { Text(uiText("Manage projects")) }
        }
    }
    // The same computer folder browser the Projects screen uses; the chosen folder is linked and the chat moves there in one step.
    if (linking && selected != null) PcFolderPicker(vm, "Link computer folder", onDismiss = { linking = false }, onChoose = { path -> linking = false; assign(selected, path, link = true) })
}
