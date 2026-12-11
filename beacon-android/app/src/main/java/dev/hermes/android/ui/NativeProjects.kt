package dev.hermes.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.core.*
import dev.hermes.android.data.projectMembershipKey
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
    return (kept + added).distinctBy(::sessionRowId)
}

private data class ProjectEditDraft(val id: String, val originalName: String, val originalDescription: String, val name: String, val description: String) : java.io.Serializable {
    val dirty get() = name != originalName || description != originalDescription
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun NativeProjectsScreen(vm: BeaconViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    // A chat's project name opens this tab on that project.
    val requested = projectOpenRequest(data[PROJECT_OPEN_KEY], System.currentTimeMillis())
    var selected by rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf(requested) }
    LaunchedEffect(requested) { if (requested.isNotBlank()) { selected = requested; vm.storeData(PROJECT_OPEN_KEY, JSONObject()) } }
    var folderPicker by rememberSaveable(ui.origin, ui.owner, ui.profile, selected) { mutableStateOf(false) }
    var menu by remember(selected) { mutableStateOf(false) }
    var editDraft by rememberSaveable { mutableStateOf<ProjectEditDraft?>(null) }
    var discardEdit by rememberSaveable { mutableStateOf(false) }
    var editSaving by remember { mutableStateOf(false) }
    var updatedHeader by rememberSaveable { mutableStateOf<Pair<String, String>?>(null) }
    val editScope = rememberCoroutineScope()
    // The actions below run outside composition, so their words are looked up here.
    val projectUpdated = uiText("Project updated")
    val folderLinked = uiText("Folder linked")
    val deleteConsequence = uiText("Its chats and files stay.")
    val removedFrom = uiText("Removed from {0}")
    val you = uiText("You"); val oneMessage = uiText("1 message"); val manyMessages = uiText("{0} messages")
    val is24Hour = android.text.format.DateFormat.is24HourFormat(androidx.compose.ui.platform.LocalContext.current)
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected, vm.client, selected) { vm.loadNativeProjects(selected) }
    BackHandler(selected.isNotBlank()) { selected = "" }
    val key = if (selected.isBlank()) "native-projects" else "native-project:$selected"
    val record = data[key]
    val project = record?.optJSONObject("project")?.takeIf { nativeProjectDetailCurrent(selected, it.string("id")) }
        ?: data.asSequence().filter { it.key.startsWith("project-of:") }.mapNotNull { it.value.optJSONObject("project") }
            .firstOrNull { nativeProjectDetailCurrent(selected, it.string("id")) }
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
            editDraft = ProjectEditDraft(id, name, description, name, description)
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
            json("id" to draft.id, "name" to draft.name.trim(), "description" to draft.description.trim()),
            refresh = false,
            successNotice = projectUpdated,
            onSuccess = { _, result ->
                val updated = result.getJSONObject("project")
                val id = updated.getString("id")
                updatedHeader = id to updated.getString("name")
                selected = id
                editDraft = null
                discardEdit = false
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
        val id = row.string("session_id", row.string("id"))
        val owner = vm.client?.scope ?: return
        val from = project ?: return
        vm.openForm(ActionForm("Remove chat from project?", "", emptyList(),
            explanation = "The chat stays in your history.", actionLabel = "Remove from project", onResult = {
                require(vm.client?.scope == owner) { "Reconnect before changing this chat." }
                removeChatFromProject(vm, id, from, removedFrom)
            }))
    }
    BackHandler(editDraft != null) {
        if (!editSaving) {
            if (discardEdit) discardEdit = false else requestEditDismiss()
        }
    }
    if (folderPicker && project != null) PcFolderPicker(vm, "Link computer folder", onDismiss = { folderPicker = false }, onChoose = { path ->
        folderPicker = false
        vm.action("/api/projects/folders/add", json("id" to selected, "path" to path), refresh = false, successNotice = folderLinked, onSuccess = { _, _ -> vm.loadNativeProjects(selected); refreshOpenChatProject(vm) })
    })
    Column(Modifier.fillMaxSize().testTag("projects-screen")) {
        Header(headerName, back = if (selected.isBlank()) null else ({ selected = "" }), menu = LocalOpenNavigationMenu.current) {
            if (selected.isBlank()) IconButton(onClick = { edit() }) { Icon(Icons.Rounded.Add, uiText("New project")) }
            else if (project != null) Box {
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
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                when {
                (record == null || record.optBoolean("_loading")) && project == null -> item { Glass(Modifier.testTag("projects-skeleton")) { SettingsSkeletonRows(3) } }
                record?.string("_error").orEmpty().isNotBlank() && project == null -> item { Glass { SettingsErrorRow(uiText("Couldn't load projects. Check your connection and try again."), { vm.loadNativeProjects(selected) }, uiText("Retry"), retryTestTag = "projects-retry") } }
                selected.isBlank() -> {
                    val projects = record?.rows("projects").orEmpty().filterNot { it.optBoolean("archived") }
                    if (projects.isEmpty()) item {
                        Glass(Modifier.fillMaxWidth()) {
                            Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = androidx.compose.ui.Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                                BeaconDustCore(56.dp)
                                Text(uiText("Your projects"), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                                Button(onClick = { edit() }) { Text(uiText("New project")) }
                            }
                        }
                    }
                    if (projects.isNotEmpty()) item(key = "project-rows") {
                        SettingsSection(testTag = "project-list") {
                            projects.forEachIndexed { index, value ->
                                if (index > 0) SettingsDivider()
                                SettingsNavRow(value.string("name").ifBlank { uiText("Project") }, { selected = value.getString("id") }, icon = Icons.Rounded.FolderOpen,
                                    value = value.string("description").ifBlank { folderSummary(value.rows("folders").size) }, testTag = "project-row:${value.getString("id")}")
                            }
                        }
                    }
                }
                project == null -> item { EmptyState(uiText("Project not found"), "", action = uiText("All projects"), onAction = { selected = "" }) }
                else -> {
                    if (project.string("description").isNotBlank()) item { Text(project.string("description"), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    item { SettingsSection(uiText("Linked folders")) {
                        project.rows("folders").forEach { folder ->
                            val path = folder.getString("path")
                            val primary = folder.optBoolean("is_primary")
                            ProjectFolderRow(folder.string("label").ifBlank { path.replace('\\', '/').trimEnd('/').substringAfterLast('/').ifBlank { path } }, path, primary,
                                onOpen = { vm.browsePcFolder(path) },
                                onMakeMain = if (primary) null else ({ vm.action("/api/projects/folders/primary", json("id" to selected, "path" to path), refresh = false, onSuccess = { _, _ -> vm.loadNativeProjects(selected) }) }),
                                onUnlink = {
                                    vm.openForm(ActionForm("Unlink folder?", "/api/projects/folders/remove", emptyList(), seed = json("id" to selected, "path" to path),
                                        explanation = "Files stay on your computer.", actionLabel = "Unlink", onResult = { vm.loadNativeProjects(selected); refreshOpenChatProject(vm) }, destructive = true))
                                })
                            SettingsDivider()
                        }
                        SettingsActionRow(uiText("Link computer folder"), { folderPicker = true }, icon = Icons.Rounded.Add, testTag = "project-link-folder-row")
                    } }
                    val tree = record?.optJSONObject("tree")
                    val allowed = tree?.optJSONArray("sessionIds")?.strings().orEmpty().toSet()
                    val listed = (tree?.rows("repos").orEmpty().flatMap { it.rows("groups").flatMap { group -> group.rows("sessions") } } + tree?.rows("previewSessions").orEmpty())
                        .filter { nativeProjectSessionAllowed(it.string("id", it.string("session_id")), it.string("profile"), ui.profile, allowed, it.optBoolean("archived")) }
                    val rows = projectChatRows(selected, record?.optLong("_cached_at") ?: 0, data, listed, ui.sessions, ui.profile)
                    item { SettingsSection(uiText("Chats"), testTag = "project-conversations") {
                        // A project's chat whose reply Hermes lost in a restart gets "Reply cut off", from the same read as the chat list.
                        val ids = rows.map { it.string("id", it.string("session_id")) }
                        LaunchedEffect(ids) { vm.refreshLostChats(ids) }
                        if (rows.isEmpty()) SettingsEmpty(uiText("No chats yet"), Icons.Rounded.ChatBubbleOutline)
                        rows.forEach { row ->
                            val sessionId = row.string("id", row.string("session_id"))
                            var actions by remember(sessionId) { mutableStateOf(false) }
                            // The drawer's History row for this chat, when the phone has it, gives the same preview and time.
                            val history = ui.sessions.firstOrNull { it.string("id", it.string("session_id")) == sessionId } ?: row
                            val preview = chatPreviewLine(history, null, you, oneMessage, manyMessages)
                            val time = rowActivityMillis(history).takeIf { it > 0 }?.let { chatListTime(it, is24Hour = is24Hour) }.orEmpty()
                            // The same row as the drawer's chat list, with the project's own menu beside it.
                            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                                ChatListRow(sessionId, row.string("title").ifBlank { uiText("Untitled chat") }, preview = preview, time = time,
                                    cutOff = "${ui.profile}:$sessionId" in ui.lostChats, modifier = Modifier.weight(1f).clickable { vm.tab("Chat"); vm.selectSession(sessionId) })
                                Box {
                                    SettingsIconButton(Icons.Rounded.MoreVert, uiText("Chat project actions"), { actions = true })
                                    GlassDropdownMenu(actions, { actions = false }) { DropdownMenuItem({ Text(uiText("Remove from project")) }, { actions = false; detach(row) }) }
                                }
                            }
                        }
                    } }
                }
                }
            }
        }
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
                    OutlinedTextField(
                        value = draft.name,
                        onValueChange = { editDraft = draft.copy(name = it) },
                        label = { Text(uiText("Name") + " *") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("project-edit-name"),
                    )
                    OutlinedTextField(
                        value = draft.description,
                        onValueChange = { editDraft = draft.copy(description = it) },
                        label = { Text(uiText("Description")) },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth().testTag("project-edit-description"),
                    )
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

/** A linked folder by its name, with a Main chip on the main one. Tapping the row shows the path and a way to open it in Files. */
@Composable private fun ProjectFolderRow(name: String, path: String, primary: Boolean, onOpen: () -> Unit, onMakeMain: (() -> Unit)?, onUnlink: () -> Unit) {
    var showPath by rememberSaveable(path) { mutableStateOf(false) }
    var actions by remember(path) { mutableStateOf(false) }
    val reveal = uiText("Show path")
    Column(Modifier.fillMaxWidth().animateContentSize(androidx.compose.animation.core.tween(if (rememberNativeMotionEnabled()) 200 else 0)).testTag("project-folder:$name")) {
        Row(Modifier.fillMaxWidth().heightIn(min = SettingsKit.RowMinHeight).clickable(onClickLabel = reveal, role = Role.Button) { showPath = !showPath }.padding(start = 16.dp, top = 4.dp, end = 4.dp, bottom = 4.dp),
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            SettingsIconTile(Icons.Rounded.Folder)
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium, maxLines = 2, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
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
    val ui by vm.ui.collectAsStateWithLifecycle()
    val data by vm.data.collectAsStateWithLifecycle()
    var directory by rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf("") }
    var address by rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf("") }
    var showHidden by rememberSaveable(ui.origin, ui.owner, ui.profile) { mutableStateOf(false) }
    val record = data["project-folder"]?.takeIf { it.string("_requested_path") == directory || it.has("_error") }
    LaunchedEffect(ui.origin, ui.owner, ui.profile, ui.connected, vm.client, directory) { vm.load("project-folder", "/api/pc/files", mapOf("path" to directory)) }
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().imePadding().fillMaxHeight(.85f).padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(uiText(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge)
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                OutlinedTextField(address, { address = it }, label = { Text(uiText("Computer folder path")) }, singleLine = true, modifier = Modifier.weight(1f).testTag("pc-folder-address"))
                TextButton(onClick = { val target = address.trim(); if (target == directory) vm.load("project-folder", "/api/pc/files", mapOf("path" to target)) else directory = target }) { Text(uiText("Go")) }
            }
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                IconButton(onClick = { directory = ""; address = "" }) { Icon(Icons.Rounded.Home, uiText("Home folder")) }
                IconButton(onClick = { directory = record?.string("parent").orEmpty(); address = directory }, enabled = !record?.string("parent").isNullOrBlank()) { Icon(Icons.Rounded.ArrowUpward, uiText("Parent folder")) }
                Text(record?.string("path").orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                IconButton(onClick = { showHidden = !showHidden }, modifier = Modifier.testTag("project-folders-show-hidden")) {
                    Icon(if (showHidden) Icons.Rounded.Visibility else Icons.Rounded.VisibilityOff, uiText(if (showHidden) "Hide hidden folders" else "Show hidden folders"))
                }
            }
            Button(onClick = { record?.getString("path")?.let(onChoose) }, enabled = record != null && !record.has("_error") && record.string("path").isNotBlank(), modifier = Modifier.fillMaxWidth().padding(bottom = 20.dp)) { Text(uiText("Use this folder")) }
            LazyColumn(Modifier.weight(1f)) {
                if (record == null) item { Glass { SettingsSkeletonRows(3) } }
                else if (record.has("_error")) item { Glass { SettingsErrorRow(uiText("Couldn't load this folder. Check your connection and try again."), { vm.load("project-folder", "/api/pc/files", mapOf("path" to directory)) }, uiText("Retry")) } }
                else {
                    val allFolders = record.rows("entries").filter { it.optBoolean("is_directory") }
                    val folders = if (showHidden) allFolders else allFolders.filterNot { it.string("name").startsWith(".") }
                    if (allFolders.isEmpty()) item { Text(uiText("No subfolders"), Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    else if (folders.isEmpty()) item { Text(uiText("Only hidden folders here. Show hidden folders to see them."), Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    items(folders, key = ::fileRowKey) { row -> ActionRow(row.getString("name"), icon = Icons.Rounded.Folder) { directory = row.getString("path"); address = directory } }
                }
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
    LaunchedEffect(sessionId) { vm.loadConversationProject(sessionId, force = false, quiet = true) }
    val current = chatProjectOf(data["project-of:$sessionId"], sessionId)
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
        Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).heightIn(max = 520.dp)) {
            Text(uiText(if (current != null) "Move to project" else "Add to project"), style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(bottom = 12.dp).semantics { heading() })
            if (scope == null) Text(reconnect, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(bottom = 12.dp))
            if (scope != null && current != null) TextButton({
                onDismiss()
                removeChatFromProject(vm, sessionId, current, removedFrom)
            }, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) { Icon(Icons.Rounded.FolderOff, null); Text(uiText("Remove from {0}").replace("{0}", current.string("name")), Modifier.padding(start = 8.dp)) }
            LazyColumn(Modifier.weight(1f, fill = false)) {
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
                if (selected == null && (record == null || record.optBoolean("_loading"))) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                else if (selected == null && record?.let { it.has("_error") && !it.has("projects") } == true) item { Text(uiText("Couldn't load projects. Check your connection and try again."), color = MaterialTheme.colorScheme.error); TextButton(onClick = { vm.loadNativeProjects() }, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Retry")) } }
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
