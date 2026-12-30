package dev.hermes.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.EditorState
import dev.hermes.android.core.*
import dev.hermes.android.data.ATTACHMENT_TOO_LARGE_ROW
import dev.hermes.android.data.AttachmentLimits
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.PC_FILES_PATH
import dev.hermes.android.data.hasPcFolder
import dev.hermes.android.data.matchesPcFolder
import dev.hermes.android.data.megabytes
import dev.hermes.android.pickedChatAttachmentLimits
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** One chip of the folder trail: what it says and the folder it opens. */
internal data class FileCrumb(val label: String, val path: String)

/** The folders from the root down to [path], on Windows (`D:\work\notes`, `D:/work/notes`, `\\server\share\x`) and POSIX paths alike; nothing for no path. */
internal fun fileBreadcrumbs(path: String): List<FileCrumb> {
    if (path.isBlank()) return emptyList()
    // The separator the host wrote first, so D:\work and D:/work each keep their own.
    val sep = path.firstOrNull { it == '\\' || it == '/' } ?: '/'
    val windows = sep == '\\' || path.first().isLetter() && path.getOrNull(1) == ':'
    val trimmed = (if (windows) path.trimEnd('/', '\\') else path.trimEnd('/')).ifEmpty { path.take(1) }
    val parts = (if (windows) trimmed.split('\\', '/') else trimmed.split('/')).toMutableList()
    val crumbs = mutableListOf<FileCrumb>()
    var base = ""
    when {
        // \\server\share: one root chip holding both.
        sep == '\\' && trimmed.startsWith("\\\\") && parts.size >= 4 -> { base = "\\\\${parts[2]}\\${parts[3]}"; crumbs += FileCrumb("${parts[2]}\\${parts[3]}", base); parts.subList(0, 4).clear() }
        // C: is a drive, not a folder: its chip opens C:\ (or C:/ as the host wrote it).
        parts[0].matches(Regex("[A-Za-z]:")) -> { base = parts[0]; crumbs += FileCrumb(parts[0], base + sep); parts.removeAt(0) }
        parts[0].isEmpty() -> { base = "$sep"; crumbs += FileCrumb("$sep", base); parts.removeAt(0) }
    }
    parts.filter { it.isNotEmpty() }.forEach { part -> base = if (base.isEmpty() || base.endsWith(sep)) base + part else "$base$sep$part"; crumbs += FileCrumb(part, base) }
    return crumbs
}

private fun managedFileTrail(path: String, parent: String, root: String): List<FileCrumb> {
    val current = fileBreadcrumbs(path).lastOrNull()?.copy(path = path) ?: return emptyList()
    if (parent == path) return listOf(current)
    val boundary = fileBreadcrumbs(root).lastOrNull()?.path
    val parents = fileBreadcrumbs(parent).let { trail ->
        val windows = parent.startsWith('\\') || parent.firstOrNull()?.isLetter() == true && parent.getOrNull(1) == ':'
        if (boundary == null) trail else trail.dropWhile {
            if (windows) !it.path.replace('\\', '/').equals(boundary.replace('\\', '/'), ignoreCase = true)
            else it.path != boundary
        }
    }
    return parents.dropLast(1) + listOfNotNull(parents.lastOrNull()?.copy(path = parent), current)
}

internal fun managedFileTrail(listing: FilesListing): List<FileCrumb> =
    managedFileTrail(listing.resolvedPath, listing.parentPath.orEmpty(), listing.root)

/** A trail of chips: the [shown] folders, with the [hidden] levels above them folded into one "…" chip. */
internal data class FileTrail(val hidden: List<FileCrumb>, val shown: List<FileCrumb>)

/** Keeps the last [keep] levels visible. Folding a single level would only swap its name for "…", so a trail folds only when two or more would hide. */
internal fun collapseFileTrail(trail: List<FileCrumb>, keep: Int = 2): FileTrail =
    if (trail.size - keep >= 2) FileTrail(trail.dropLast(keep), trail.takeLast(keep)) else FileTrail(emptyList(), trail)

/** How much of the trail the row shows, fullest first. */
internal enum class TrailFold { Whole, HomeFolded, LastOnly }

/** One fold of the trail: [menu] levels (and Home, when [homeInMenu]) behind the "…" chip, then the [shown] chips. */
internal class FileTrailView(val menu: List<FileCrumb>, val homeInMenu: Boolean, val shown: List<FileCrumb>) {
    val hasMenu: Boolean get() = homeInMenu || menu.isNotEmpty()
}

/** What [fold] of [trail] shows. Home folds into the "…" menu before any level the row keeps; a trail with no levels is only ever whole. */
internal fun fileTrailView(trail: List<FileCrumb>, fold: TrailFold): FileTrailView {
    val kept = collapseFileTrail(trail)
    return when {
        trail.isEmpty() || fold == TrailFold.Whole -> FileTrailView(kept.hidden, false, kept.shown)
        fold == TrailFold.HomeFolded -> FileTrailView(kept.hidden, true, kept.shown)
        else -> FileTrailView(trail.dropLast(1), true, trail.takeLast(1))
    }
}

/** The folds worth measuring for [trail], fullest first; the last-level-only fold is left out when folding Home already leaves one level. */
internal fun fileTrailFolds(trail: List<FileCrumb>): List<TrailFold> = when {
    trail.isEmpty() -> listOf(TrailFold.Whole)
    fileTrailView(trail, TrailFold.HomeFolded).shown.size > 1 -> TrailFold.entries
    else -> listOf(TrailFold.Whole, TrailFold.HomeFolded)
}

/** The first of [folds] whose measured width ([widths], in the same order, in pixels) fits [available]; the last fold when none does. */
internal fun chooseTrailFold(folds: List<TrailFold>, widths: List<Int>, available: Int): TrailFold =
    folds.zip(widths).firstOrNull { (_, width) -> width <= available }?.first ?: folds.last()

/** Where Files opens: the folder last browsed on this account, else the main folder of the first project that has one. */
internal fun initialFilesFolder(saved: String, projects: JSONObject?): String {
    if (saved.isNotBlank()) return saved
    return projects?.rows("projects").orEmpty().filterNot { it.optBoolean("archived") }.firstNotNullOfOrNull { project ->
        val folders = project.rows("folders")
        (folders.firstOrNull { it.optBoolean("is_primary") } ?: folders.firstOrNull())?.string("path")?.takeIf(String::isNotBlank)
    }.orEmpty()
}

/** Only an account with no saved folder may move to its first project folder; a saved Home or other folder stays. */
internal fun filesAutoProjectFolder(saved: String?, projects: JSONObject?): String =
    if (saved == null) initialFilesFolder("", projects) else ""

/** Hermes' file rows carry `mtime` in seconds; keep epoch milliseconds for display and thumbnail identity. */
internal fun fileModifiedMillis(row: JSONObject): Long {
    val value = row.opt("mtime")
    val number = (value as? Number)?.toDouble() ?: (value as? String)?.toDoubleOrNull() ?: return 0L
    return number.takeIf { it.isFinite() && it > 0 }?.let { if (it < 100_000_000_000L) (it * 1000).toLong() else it.toLong() } ?: 0L
}

/** The next ancestor to try when Hermes says a saved folder no longer exists; the home folder is the final fallback. */
internal fun pcFolderFallback(path: String): String? {
    if (path.isBlank()) return null
    return fileBreadcrumbs(path).dropLast(1).lastOrNull()?.path ?: ""
}

/** The plugin's reasons a file cannot be edited here, in plain words; anything else is shown as it is. */
internal fun editBlockedWords(reason: String): String = when (reason) {
    "This file is not valid UTF-8. Download it to edit." -> "This file isn't plain text. Download it to edit."
    "This preview is shortened. Download the complete file to edit it." -> "Only part of this file is shown. Download it to edit."
    else -> reason
}
@Composable fun SpacesScreen(vm: BeaconViewModel, onBack: (() -> Unit)? = null) {
    val data by vm.data.collectAsStateWithLifecycle()
    val editor by vm.editor.collectAsStateWithLifecycle()
    val scope = vm.pcScope()
    val profileKey = scope?.copy(session = "")?.key.orEmpty()
    val is24Hour = android.text.format.DateFormat.is24HourFormat(LocalContext.current)
    val jump = remember(scope?.key) { vm.consumeFilesFolderJump()?.also { path -> vm.updateFilesExplorer(FilesExplorerHost.Files, scope) { it.resetTo(path) } } }
    val entryPath = remember(scope?.key) { jump ?: vm.filesEntryFolder() }
    // Home is an explicit choice; only an unset folder may switch once to the first project folder when projects arrive.
    val projectFolder = if (jump == null) filesAutoProjectFolder(vm.pcSavedFolder(), data["native-projects"]) else ""
    LaunchedEffect(scope?.key, projectFolder) {
        if (jump == null && projectFolder.isNotBlank()) vm.updateFilesExplorer(FilesExplorerHost.Files, scope) { it.updateInitial(projectFolder) }
    }
    val editorVisible = editor.path.isNotBlank() && editor.scope?.copy(session = "") == scope
    val reconnectMessage = uiText("Reconnect to Hermes")
    val reopenUpload = uiText("The profile changed. Upload again.")
    val reopenDownload = uiText("The profile changed. Download again.")
    val inFolder = uiText("In {folder}")

    fun canWriteHere(listing: FilesListing, visit: FileVisit): Boolean {
        if (vm.client == null) return false
        // No answer for this folder yet is fine: the page shows its last one. A refused or different one is not.
        val current = vm.data.value["files"]?.takeIf { it.matchesPcFolder(scope, visit.requestedPath) }
        val explorer = vm.filesExplorer(FilesExplorerHost.Files, scope).value
        return scope != null && vm.pcScope() == scope && explorer.pending == null &&
            explorer.current?.id == visit.id &&
            (current == null || current.hasPcFolder() && !current.has("_error") && current.string("path") == listing.resolvedPath)
    }

    var uploadRequest by remember { mutableStateOf<Triple<BeaconClient, Scope?, String>?>(null) }
    val upload = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val request = uploadRequest
        uploadRequest = null
        if (uris.isNotEmpty()) {
            if (request != null && vm.client === request.first && vm.pcScope() == request.second) uris.distinct().forEach { vm.upload(it, true, request.third) }
            else vm.notice(reopenUpload)
        }
    }
    var downloadRequest by remember { mutableStateOf<Pair<Pair<BeaconClient, Scope?>, String>?>(null) }
    val download = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val request = downloadRequest
        downloadRequest = null
        if (uri != null) {
            if (request != null && vm.client === request.first.first && vm.pcScope() == request.first.second) vm.exportFile(uri, request.second, pc = true)
            else vm.notice(reopenDownload)
        }
    }

    val createFile: (FilesListing, FileVisit) -> Unit = { listing, visit ->
        val actual = listing.resolvedPath
        if (vm.client == null) vm.notice(reconnectMessage)
        else if (canWriteHere(listing, visit)) {
            vm.openForm(
                ActionForm(
                    "Create file", "/api/pc/file/create",
                    listOf(Field("name", "File name", required = true, ltr = true, errorHere = true), Field("content", "Initial content", FieldType.MULTILINE)),
                    json("path" to (if (actual.startsWith('/')) actual.trimEnd('/') else actual.trimEnd('/', '\\')) + "/"),
                    explanation = inFolder.replace("{folder}", folderLabel(actual)),
                    onResult = {
                        if (vm.pcScope() == scope) vm.load("files", PC_FILES_PATH, mapOf("path" to visit.requestedPath))
                    },
                    shape = ::newFilePath,
                ),
            )
        }
    }

    val memory = remember(profileKey) { FilesPageMemory() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        // Inside Settings' detail pane Files gets less than the window; split only when this width fits both panes.
        val density = LocalDensity.current
        val wide = with(density) { maxWidth.roundToPx() >= FILES_SPLIT_MIN_WIDTH_DP.dp.roundToPx() }
        val browser: @Composable (Modifier) -> Unit = { modifier ->
            key(profileKey) {
                FilesExplorerBrowser(
                    vm = vm,
                    scope = scope,
                    host = FilesExplorerHost.Files,
                    loadKey = "files",
                    initialPath = entryPath,
                    title = "Files",
                    allowFiles = true,
                    modifier = modifier,
                    is24Hour = is24Hour,
                    editor = editor,
                    detailVisible = wide && editorVisible,
                    onDismissDetail = { vm.closeEditor() },
                    onBackHost = onBack,
                    onOpenFile = { row, listing, visit ->
                        if (vm.pcScope() == scope && listing.resolvedPath.isNotBlank()) {
                            vm.openPcFile(row.path, EditorState.FolderRow(row.key, listing.resolvedPath, visit.requestedPath))
                        }
                    },
                    onDownload = { row ->
                        val active = vm.client
                        if (active == null) vm.notice(reconnectMessage)
                        else if (active.scope == scope) {
                            downloadRequest = (active to scope) to row.path
                            download.launch(row.name)
                        }
                    },
                    onAsk = { row -> vm.viewModelScope.launch { askBeaconAboutFile(vm, scope, row.toJson()) } },
                    onCreateFile = createFile,
                    memory = memory,
                    overlay = { listing, visit ->
                        if (canWriteHere(listing, visit)) {
                            val uploadLabel = uiText("Upload to this folder")
                            BeaconCreateFab(
                                label = uiText("Upload"),
                                onClick = {
                                    val active = vm.client
                                    if (active == null) vm.notice(reconnectMessage)
                                    else if (canWriteHere(listing, visit)) {
                                        uploadRequest = Triple(active, scope, listing.resolvedPath)
                                        upload.launch(arrayOf("*/*"))
                                    }
                                },
                                modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp),
                                testTag = "files-upload",
                                contentDescription = uploadLabel,
                            )
                        }
                    },
                )
            }
        }
        Row(Modifier.fillMaxSize()) {
            if (wide || !editorVisible) {
                browser(if (wide) Modifier.width(FILES_LIST_WIDTH_DP.dp).fillMaxHeight() else Modifier.fillMaxSize())
            }
            if (wide) VerticalDivider()
            if (wide || editorVisible) key(profileKey, editor.path) {
                BackHandler(!wide) { vm.closeEditor() }
                FileEditor(vm, Modifier.weight(1f), back = { vm.closeEditor() })
            }
        }
    }
}
/**
 * The folder trail on one line. The fullest fold that the measured row fits is shown: Home folds into the "…" menu before a level
 * is dropped, so a deep path reads "… › Documents › Atelier relaunch" from the leading edge. It scrolls, with a fade, only when even the last level does not fit.
 */
@Composable internal fun FileTrailRow(trail: List<FileCrumb>, onOpen: (String) -> Unit) {
    val folds = remember(trail) { fileTrailFolds(trail) }
    val scroll = rememberScrollState()
    SubcomposeLayout(Modifier.fillMaxWidth()) { constraints ->
        // Each fold is measured as it would be drawn, with no width limit, fullest first, until one fits; those the row cannot hold are never placed.
        val widths = mutableListOf<Int>()
        for (fold in folds.dropLast(1)) {
            widths += subcompose(fold) { TrailChips(trail, fileTrailView(trail, fold), onOpen, probe = true) }.maxOf { it.measure(Constraints()).width }
            if (widths.last() <= constraints.maxWidth) break
        }
        val chosen = chooseTrailFold(folds, widths, constraints.maxWidth)
        val row = subcompose("visible") {
            Box(Modifier.fillMaxWidth().chipRowEdgeFade(scroll).horizontalScroll(scroll).testTag("files-path")) { TrailChips(trail, fileTrailView(trail, chosen), onOpen, probe = false) }
        }.map { it.measure(constraints) }
        layout(row.maxOf { it.width }, row.maxOf { it.height }) { row.forEach { it.place(0, 0) } }
    }
}

/** The chips of one fold; [probe] draws the same chips with no tags or semantics, only to be measured. */
@Composable private fun TrailChips(trail: List<FileCrumb>, view: FileTrailView, onOpen: (String) -> Unit, probe: Boolean) {
    fun Modifier.tagged(tag: String) = if (probe) this else testTag(tag)
    val arrow: @Composable () -> Unit = { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
    Row((if (probe) Modifier.clearAndSetSemantics { } else Modifier).padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (!view.homeInMenu) AssistChip(onClick = { onOpen("") }, label = { Text(uiText("Home")) }, leadingIcon = { Icon(Icons.Rounded.Home, null, Modifier.size(18.dp)) }, colors = plainChipColors(), modifier = Modifier.tagged("files-crumb-home"))
        if (view.hasMenu) {
            if (!view.homeInMenu) arrow()
            // The levels above the ones shown (and Home, once it folds) sit behind one chip that opens the full path.
            var fullPath by remember { mutableStateOf(false) }
            val fullPathLabel = uiText("Show full path")
            Box {
                // Once Home folds into the menu this chip is the trail's root, so it reads as the home icon; a fold of middle levels only keeps the ellipsis.
                AssistChip(onClick = { fullPath = true }, label = { if (view.homeInMenu) Icon(Icons.Rounded.Home, null, Modifier.size(18.dp)) else Text("…") }, colors = plainChipColors(), modifier = Modifier.semantics { contentDescription = fullPathLabel }.tagged("files-crumb-more"))
                GlassDropdownMenu(fullPath, { fullPath = false }) {
                    if (view.homeInMenu) DropdownMenuItem({ Text(uiText("Home")) }, { fullPath = false; onOpen("") }, Modifier.testTag("files-crumb-home-menu"), leadingIcon = { Icon(Icons.Rounded.Home, null) })
                    view.menu.forEach { crumb ->
                        DropdownMenuItem({ FileName(crumb.label) },
                            { fullPath = false; onOpen(crumb.path) }, Modifier.testTag("files-crumb-menu:" + crumb.path))
                    }
                }
            }
        }
        view.shown.forEachIndexed { shownIndex, crumb ->
            val index = trail.size - view.shown.size + shownIndex
            arrow()
            AssistChip(onClick = { onOpen(crumb.path) }, label = { FileName(crumb.label, Modifier.widthIn(max = 160.dp * LocalDensity.current.fontScale)) }, colors = plainChipColors(), modifier = Modifier.tagged("files-crumb:$index"))
        }
    }
}

@Composable private fun FileEditor(vm: BeaconViewModel, modifier: Modifier, back: () -> Unit) {
    val editor by vm.editor.collectAsStateWithLifecycle()
    var preview by rememberSaveable { mutableStateOf(false) }
    var review by rememberSaveable(editor.scope, editor.reviewRequired) { mutableStateOf(false) }
    if (editor.path.isBlank() || editor.scope?.copy(session = "") != vm.pcScope()) {
        Box(modifier) { EmptyState(uiText("Open a file"), "", Icons.Rounded.Description) }
        return
    }
    val extension = editor.extension
    val media = editor.media
    val editable = editor.editable
    Column(modifier.fillMaxHeight()) {
        Header(folderLabel(editor.path), if (!editor.opened) "" else uiText(if (editor.reviewRequired) "Review restored changes" else if (editor.dirty) "Unsaved changes" else if (editable) "Edit file" else "Preview"), back, titleOverflow = TextOverflow.MiddleEllipsis) {
            if (editable) IconButton(onClick = { preview = !preview }) { Icon(if (preview) Icons.Rounded.Edit else Icons.Rounded.Visibility, uiText(if (preview) "Edit source" else "Preview")) }
            if (editable) Button(onClick = { vm.saveEditor() }, enabled = editor.dirty && !editor.saving && !editor.reviewRequired, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText(if (editor.saving) "Saving" else "Save")) }
        }
        if (editor.error.isNotBlank()) Text(uiText(editor.error), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.error)
        if (!editor.opened) {
            if (editor.loading) GoldThread(true, Modifier.fillMaxWidth())
            // Retrying a file the phone refused for its size asks the same question again, so the editor offers no Retry there.
            else if (editor.errorStatus != 413) TextButton(onClick = vm::retryEditor) { Text(uiText("Retry")) }
            return@Column
        }
        if (editor.metadata.string("edit_blocked_reason").isNotBlank()) Text(uiText(editBlockedWords(editor.metadata.string("edit_blocked_reason"))), Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
        if (editor.reviewRequired && editable) {
            Text(uiText("The file changed since your draft. Compare before saving."), Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { review = true }, enabled = !editor.saving, modifier = Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp)) { Text(uiText("Review changes")) }
        }
        if (editor.dirty || editor.reviewRequired) OutlinedButton(enabled = !editor.saving && !editor.loading, onClick = { vm.openForm(ActionForm("Discard local changes", "", emptyList(), actionLabel = "Discard", onResult = { vm.discardEditor() }, destructive = true)) }, modifier = Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp), colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(uiText("Discard changes")) }
        if (media) Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(16.dp)) { MediaPreview(vm, editor.path, endpoint = if (editor.pc) "/api/files/download" else "/api/file/raw", origin = editor.scope) }
        else if (extension == "xlsx") LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) { editor.text.text.split(Regex("(?m)(?=^Sheet: )")).forEach { sheet -> item { Text(sheet.lineSequence().firstOrNull().orEmpty(), style = MaterialTheme.typography.titleMedium); NativeTable(sheet.lineSequence().drop(1).filter(String::isNotBlank).map { it.split('\t') }.toList(), vm) } } }
        else if (extension == "pptx") LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) { editor.text.text.split(Regex("(?m)(?=^Slide )")).forEach { slide -> item { Surface(color = MaterialTheme.colorScheme.surfaceContainer) { Text(slide, Modifier.padding(24.dp), style = MaterialTheme.typography.bodyLarge) } } } }
        else if (preview || !editable) LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp)) { item { if (extension in setOf("md", "markdown", "docx")) Markdown(editor.text.text, vm) else CodeBlock(extension, editor.text.text, vm) } }
        else OutlinedTextField(editor.text, vm::editorText, modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp).imePadding(), textStyle = MaterialTheme.typography.bodyLarge.copy(fontFamily = if (extension == "docx") FontFamily.Default else FontFamily.Monospace).fileDirection(extension), enabled = editable, placeholder = { Text(uiText("File content")) })
    }
    if (review && editor.reviewRequired) AlertDialog(onDismissRequest = { review = false }, title = { Text(uiText("Review file versions")) },
        text = { LazyColumn(Modifier.heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { Text(uiText("Use your draft, then Save to replace the file.")) }
            item { Text(uiText("Saved on computer"), style = MaterialTheme.typography.titleSmall); CodeBlock(extension, editor.metadata.string("content", editor.serverText), vm) }
            item { Text(uiText("Your draft"), style = MaterialTheme.typography.titleSmall); CodeBlock(extension, editor.text.text, vm) }
        } }, confirmButton = { TextButton(onClick = { review = false; vm.acceptEditorBase() }) { Text(uiText("Use my draft")) } },
        dismissButton = { TextButton(onClick = { review = false }) { Text(uiText("Back to editor")) } })
}

/** A file or folder row's list key. Windows shortcut folders (My Documents, Application Data) are listed under the path of the
 *  folder they point to, so a path alone repeats in one listing and a lazy list throws on the duplicate key while scrolling. */
internal fun fileRowKey(row: org.json.JSONObject): String = row.string("path") + "\u0000" + row.string("name")

/** The last folder name, for "In {folder}"; a bare drive like C: shows as it is. */
internal fun folderLabel(folder: String): String = fileBreadcrumbs(folder).lastOrNull()?.label ?: folder

/** The create form asks only for a name; the path is the shown folder plus the name. */
internal fun newFilePath(body: JSONObject): JSONObject = body.copy().apply { put("path", body.optString("path") + body.optString("name").trim()); remove("name") }

/** One file's actions menu, shared by the list row and the grid tile. */
@Composable internal fun FileActions(file: JSONObject, onDownload: () -> Unit, onAsk: () -> Unit, accessibleName: String = file.string("name")) {
    val path = file.getString("path")
    var actions by remember(path) { mutableStateOf(false) }
    val label = uiText("Actions for {name}").replace("{name}", accessibleName)
    Box {
        IconButton(onClick = { actions = true }, modifier = Modifier.testTag("file-actions:$path")) { Icon(Icons.Rounded.MoreVert, label) }
        GlassDropdownMenu(actions, { actions = false }) {
            DropdownMenuItem({ Text(uiText("Download")) }, onClick = { actions = false; onDownload() })
            DropdownMenuItem({ Text(assistantText("Ask Beacon about this")) }, onClick = { actions = false; onAsk() },
                modifier = Modifier.testTag("file-ask:$path"), leadingIcon = { BeaconMark(size = 20.dp) })
        }
    }
}

/**
 * Ask Beacon downloads the PC file into cache/exports (the existing FileProvider path), opens a new chat, and attaches the download to
 * its draft through [BeaconViewModel.upload]. It never sends; a download failure stays in Files with the usual notice.
 */
internal suspend fun askBeaconAboutFile(vm: BeaconViewModel, scope: Scope?, file: JSONObject) {
    val path = file.optString("path")
    val name = file.optString("name").ifBlank { receivedFileName(path) }
    val client = vm.client
    if (client == null) { vm.notice("Reconnect to Hermes"); return }
    if (scope == null || path.isBlank() || !client.scope.sameAccount(scope) || client.scope.profile != scope.profile) {
        vm.notice("Couldn't attach this file.")
        return
    }
    val mime = receivedFileMime(name)
    val (authority, limits) = pickedChatAttachmentLimits(client) ?: (false to AttachmentLimits())
    val limit = chatAttachmentDownloadLimit(authority, limits, name, mime)
    val temp = withContext(Dispatchers.IO) { attachmentExportFile(vm.app.cacheDir, name, mediaOwner(scope)) }
    var handed = false
    var finished = false
    try {
        try {
            withContext(Dispatchers.IO) {
                temp.outputStream().use { output ->
                    client.copyTo("/api/files/download", output, mapOf("session_id" to scope.session, "path" to path), limit = limit)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            vm.notice(if (fileTooLarge(e)) dev.hermes.android.push.serviceText(vm.app, ATTACHMENT_TOO_LARGE_ROW).replace("{0}", megabytes(limit)) else fileDownloadError(e))
            return
        }
        if (vm.client !== client) return
        try {
            val opened = CompletableDeferred<String>()
            vm.newChat(onOpened = { opened.complete(it) }).join()
            vm.awaitSelection()
            if (!opened.isCompleted || vm.chat.value.sessionId != opened.getCompleted() || vm.client !== client) {
                vm.notice("Couldn't attach this file.")
                return
            }
            val uri = FileProvider.getUriForFile(vm.app, vm.app.packageName + ".files", temp)
            handed = true
            vm.upload(uri).join()
            finished = true
            if (vm.attachments.value.none { it.optString("name") == temp.name }) vm.notice("Couldn't attach this file.")
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            vm.notice("Couldn't attach this file.")
        }
    } finally {
        // A cancelled upload keeps reading the exported file in the view model's own scope; the export sweeper clears it later.
        if (!handed || finished) temp.delete()
    }
}
