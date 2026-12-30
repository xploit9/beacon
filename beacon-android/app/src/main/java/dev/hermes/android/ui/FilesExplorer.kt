package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import android.text.format.Formatter
import androidx.activity.compose.BackHandler
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.NoteAdd
import androidx.compose.material.icons.automirrored.rounded.ViewList
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.GridView
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.EditorState
import dev.hermes.android.core.Scope
import dev.hermes.android.core.receivedFileCategory
import dev.hermes.android.core.receivedFileType
import dev.hermes.android.data.PC_FILES_PATH
import dev.hermes.android.data.PC_FOLDER_REFUSED
import dev.hermes.android.data.hasPcFolder
import dev.hermes.android.data.matchesPcFolder
import dev.hermes.android.data.pcFolderGone
import dev.hermes.android.voice.hapticsEnabled
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.withContext
import org.json.JSONObject

private data class FilesSceneState(val id: Long, val depth: Int)

internal data class FilesLayoutCacheKey(
    val visitId: Long,
    val path: String,
    val showHidden: Boolean,
    val order: FilesOrder,
    val locale: String,
    val host: FilesExplorerHost,
)

internal data class FilesPageSnapshot(
    val visit: FileVisit,
    val listing: FilesListing? = null,
    val errorRecord: JSONObject? = null,
    val order: FilesOrder = FilesOrder.Name,
    val showHidden: Boolean = false,
    val offline: Boolean = false,
    val clientReady: Boolean = false,
    val refreshing: Boolean = false,
    val slow: Boolean = false,
    val fresh: Boolean = false,
    val notice: FilesNotice? = null,
)

/** What the open folders last showed and how they were sorted; the screen keeps it while a file covers the list. */
internal class FilesPageMemory {
    val snapshots = mutableStateMapOf<Long, FilesPageSnapshot>()
    val layouts = mutableMapOf<FilesLayoutCacheKey, FilesLayout>()
}

private data class ParsedFileAnswer(val record: JSONObject, val listing: FilesListing?)

private sealed interface FilesGridItem {
    val key: String
    data class Heading(val section: FilesSection) : FilesGridItem { override val key = "heading:${section.kind.name}" }
    data class Entry(val row: FilesRow, val besideFiles: Boolean) : FilesGridItem { override val key = row.key }
}

@Composable
internal fun FilesExplorerBrowser(
    vm: BeaconViewModel,
    scope: Scope?,
    host: FilesExplorerHost,
    loadKey: String,
    initialPath: String,
    title: String,
    allowFiles: Boolean,
    is24Hour: Boolean = false,
    editor: EditorState? = null,
    detailVisible: Boolean = false,
    onDismissDetail: () -> Unit = {},
    onBackHost: (() -> Unit)? = null,
    onOpenFile: (FilesRow, FilesListing, FileVisit) -> Unit = { _, _, _ -> },
    onDownload: (FilesRow) -> Unit = {},
    onAsk: (FilesRow) -> Unit = {},
    onCreateFile: ((FilesListing, FileVisit) -> Unit)? = null,
    overlay: (@Composable BoxScope.(FilesListing, FileVisit) -> Unit)? = null,
    footer: (@Composable (FilesListing?) -> Unit)? = null,
    memory: FilesPageMemory = remember { FilesPageMemory() },
    modifier: Modifier = Modifier.fillMaxSize(),
) {
    val explorer by vm.filesExplorer(host, scope).collectAsStateWithLifecycle()
    val recents by vm.filesRecents(scope).collectAsStateWithLifecycle()
    val folderRecord = vm.dataValue(loadKey)
    val ui by vm.ui.collectAsStateWithLifecycle()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val client = vm.client
    val context = LocalContext.current
    val density = LocalDensity.current
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val haptic = LocalHapticFeedback.current
    val hapticsOn = hapticsEnabled(context)
    val thumbnailNetwork = rememberThumbnailAutoFetch()
    val imeVisible = WindowInsets.ime.getBottom(density) > 0
    val locale = uiLocale()
    val profileKey = scope?.copy(session = "")?.key.orEmpty()
    val scopeKey = scope?.key.orEmpty()
    val clientReady = client != null && scope != null && vm.client === client && vm.pcScope() == scope
    val offline = client == null && !ui.loading && !ui.restoringSession

    fun tick() { if (hapticsOn) haptic.performHapticFeedback(HapticFeedbackType.SegmentTick) }

    val initialHome = host == FilesExplorerHost.Files && initialPath.isBlank() && vm.pcSavedFolder()?.isBlank() == true
    LaunchedEffect(scope, host, initialPath) {
        vm.updateFilesExplorer(host, scope) { it.ensureInitial(initialPath, explicitHome = initialHome) }
    }
    LaunchedEffect(scope, host, ui.connected) {
        if (scope != null) vm.ensureLoaded("native-projects", "/api/projects")
    }

    val activeId = explorer.activeId
    val requestKey = explorer.activeRequest
    val record = remember(folderRecord, scope?.key, requestKey) {
        folderRecord?.takeIf { it.matchesPcFolder(scope, requestKey) }
    }
    val parseRecord = record?.takeIf { it.hasPcFolder() && it.optInt("_status") !in setOf(401, 403) }
    val parsed by produceState<ParsedFileAnswer?>(initialValue = null, parseRecord, requestKey) {
        val source = parseRecord
        value = if (source == null) null else withContext(Dispatchers.Default) { ParsedFileAnswer(source, parseFileListing(source, requestKey)) }
    }
    // The rows of this folder stay while its newer answer is still being read.
    val liveListing = parsed?.listing?.takeIf { it.requestedPath == requestKey }
    val errorRecord = record?.takeIf { it.has("_error") }
    val loadRefreshing = loadKey in refreshing
    val malformedListing = record != null && errorRecord == null && liveListing == null && parsed?.record === parseRecord &&
        !loadRefreshing && clientReady && !offline
    val malformedError = remember(malformedListing) { if (malformedListing) JSONObject().put("_error", true) else null }
    val fresh = liveListing != null && !liveListing.stale && errorRecord == null && clientReady

    var goOpen by rememberSaveable(scope?.key, host) { mutableStateOf(false) }
    var goPath by rememberSaveable(scope?.key, host) { mutableStateOf("") }
    var goProbePath by rememberSaveable(scope?.key, host) { mutableStateOf<String?>(null) }
    var goStarted by rememberSaveable(scope?.key, host) { mutableStateOf(false) }
    var goError by rememberSaveable(scope?.key, host) { mutableStateOf<FilesErrorKind?>(null) }
    val goProbeRecord = remember(folderRecord, scope?.key, goProbePath) {
        goProbePath?.let { target -> folderRecord?.takeIf { it.matchesPcFolder(scope, target) } }
    }
    val goParse = goProbeRecord?.takeIf { it.hasPcFolder() && it.optInt("_status") !in setOf(401, 403) }
    val goParsed by produceState<ParsedFileAnswer?>(null, goParse, goProbePath) {
        val target = goProbePath
        val source = goParse
        value = if (source == null || target == null) null else withContext(Dispatchers.Default) { ParsedFileAnswer(source, parseFileListing(source, target)) }
    }
    val goAnswer = goParsed?.takeIf { it.record === goParse }
    val goListing = goAnswer?.listing?.takeIf { it.requestedPath == goProbePath }
    val goErrorRecord = goProbeRecord?.takeIf { it.has("_error") }
    val goFresh = goListing != null && goListing?.stale == false && goErrorRecord == null && clientReady
    val goMalformed = goOpen && goStarted && goProbePath != null && goProbeRecord != null && goErrorRecord == null && goListing == null &&
        (goParse == null || goAnswer != null) &&
        !loadRefreshing && clientReady && !offline
    LaunchedEffect(goProbePath, loadRefreshing) { if (goProbePath != null && loadRefreshing) goStarted = true }

    var slow by remember(activeId, requestKey) { mutableStateOf(false) }
    LaunchedEffect(activeId, requestKey, record, liveListing, clientReady, offline) {
        if (activeId == null || record != null || liveListing != null || !clientReady || offline) {
            slow = false
            return@LaunchedEffect
        }
        delay(2_000)
        if (requestKey == vm.filesExplorer(host, scope).value.activeRequest && record == null) slow = true
    }

    val snapshots = memory.snapshots
    val anchors = remember(host, profileKey) { mutableMapOf<Long, Pair<Int, Int>>() }
    val knownFolderCounts = (explorer.stack.asReversed() + snapshots.values.map { it.visit }).mapNotNull { visit ->
        visit.knownCount?.let { (visit.resolvedPath.ifBlank { visit.requestedPath }) to it }
    }
    val activeVisit = explorer.pending?.let { pending ->
        FileVisit(pending.id, pending.requestedPath, pending.explicitHome, chosenRowKey = pending.chosenRowKey, parentVisitId = pending.parentVisitId)
    } ?: explorer.current
    val homePath = explorer.stack.firstOrNull { it.requestedPath.isBlank() }?.resolvedPath.orEmpty()
    val prior = activeId?.let { snapshots[it] }
    val livePage = activeVisit?.let { visit ->
        val sameRequest = prior?.visit?.requestedPath == visit.requestedPath
        val keepListing = liveListing ?: prior?.listing?.takeIf { sameRequest }
        val nextError = when {
            errorRecord != null -> errorRecord
            record != null -> malformedError
            sameRequest -> prior?.errorRecord
            else -> null
        }
        FilesPageSnapshot(
            visit = visit,
            listing = keepListing,
            errorRecord = nextError,
            order = explorer.order,
            showHidden = explorer.showHidden,
            offline = offline,
            clientReady = clientReady,
            refreshing = loadKey in refreshing,
            slow = slow,
            fresh = fresh && liveListing?.requestedPath == requestKey && explorer.pending == null,
            notice = explorer.notice,
        )
    }
    val liveSnapshot = livePage?.takeIf { it.visit.id == activeId }
    // The folder on screen is used from its own last answer; the fresh one replaces it when it lands.
    val usable = liveSnapshot?.takeIf { explorer.pending == null && !goOpen && clientReady && it.errorRecord == null }
    SideEffect {
        val page = liveSnapshot ?: return@SideEffect
        if (snapshots[page.visit.id] != page) snapshots[page.visit.id] = page
        if (snapshots.size > 4) snapshots.keys.filterNot { it in explorer.stack.map(FileVisit::id) || it == activeId }.take(snapshots.size - 4).forEach { snapshots.remove(it) }
    }

    LaunchedEffect(scope, host, activeId, requestKey, client) {
        if (scope == null || activeId == null) return@LaunchedEffect
        // Hermes is asked whenever a folder opens, so a file it just made shows; the saved rows stay meanwhile.
        // Go's read shares this slot: after a new connection the folder it waits for is asked again, not the one under it.
        vm.load(loadKey, PC_FILES_PATH, mapOf("path" to (goProbePath?.takeIf { goError == null } ?: requestKey)))
    }

    var menuOpen by remember(activeId) { mutableStateOf(false) }
    var sortOpen by remember(activeId) { mutableStateOf(false) }
    var entryOrigin by remember(host, profileKey) { mutableStateOf<Rect?>(null) }

    fun clearGo(clearPath: Boolean = false) {
        goOpen = false; goProbePath = null; goStarted = false; goError = null
        if (clearPath) goPath = ""
    }

    fun saveAnchor(visitId: Long?) {
        if (scope == null || visitId == null) return
        val anchor = anchors[visitId] ?: return
        vm.updateFilesExplorer(host, scope) { it.setScrollFor(visitId, anchor.first, anchor.second) }
    }

    fun confirmMatching(requestId: Long, listing: FilesListing) {
        if (scope == null) return
        val before = vm.filesExplorer(host, scope).value
        val after = before.confirmListing(requestId, listing)
        if (after === before) return
        val pending = before.pending
        val entered = pending != null && pending.id == requestId && pending.tickOnCommit
        vm.updateFilesExplorer(host, scope) { it.confirmListing(requestId, listing) }
        if (entered) tick()
        if (!listing.stale && errorRecord == null && record != null) {
            if (listing.requestedPath.isNotBlank()) vm.rememberExplorerRecent(scope, listing.resolvedPath)
            if (host == FilesExplorerHost.Files) vm.rememberPcFolder(listing.requestedPath, scope)
        }
    }

    LaunchedEffect(activeId, liveListing, fresh, errorRecord) {
        val id = activeId ?: return@LaunchedEffect
        val listing = liveListing ?: return@LaunchedEffect
        if (listing.requestedPath != requestKey) return@LaunchedEffect
        confirmMatching(id, listing)
    }

    // A local failure either leaves the parent folder (pending) or walks a confirmed folder to its nearest ancestor once.
    LaunchedEffect(activeId, requestKey, errorRecord, offline, loadRefreshing) {
        if (scope == null || errorRecord == null || offline || loadRefreshing) return@LaunchedEffect
        val status = errorRecord.optInt("_status").takeIf { it > 0 }
        if (status == null || status !in PC_FOLDER_REFUSED) return@LaunchedEffect
        val folderGone = errorRecord.pcFolderGone()
        val before = vm.filesExplorer(host, scope).value
        val saved = vm.pcFolder()
        val failedPath = before.pending?.takeIf { it.id == activeId }?.requestedPath ?: before.current?.takeIf { it.id == activeId }?.requestedPath
        val forgetSaved = saved?.let { savedPath ->
            failedPath?.let { failed -> if (savedPath.isBlank()) failed.isBlank() else sameFileLocation(savedPath, failed) }
        } == true
        // A folder Hermes no longer has, or will not open, must not stay the one a later start asks for first.
        if ((folderGone || status == 400 || status == 403) && forgetSaved) vm.forgetPcFolder(scope)
        when {
            before.pending != null && before.pending.id == activeId -> {
                vm.updateFilesExplorer(host, scope) { it.failedPending(status, folderGone) }
            }
            before.pending == null && before.current?.id == activeId -> {
                entryOrigin = null
                vm.updateFilesExplorer(host, scope) { it.failedCurrent(status, folderGone) }
            }
        }
    }

    LaunchedEffect(goOpen, goProbePath, goListing, goErrorRecord, goFresh, goMalformed, offline) {
        if (!goOpen) return@LaunchedEffect
        val target = goProbePath ?: return@LaunchedEffect
        when {
            goFresh && goListing?.requestedPath == target -> {
                val confirmed = goListing ?: return@LaunchedEffect
                if (scope != null) {
                    val before = vm.filesExplorer(host, scope).value
                    if (before.sameDestination(target, explicitHome = false)) {
                        // The probe used the read slot; put the shown folder's own answer back before closing Go.
                        vm.ensureLoaded(loadKey, PC_FILES_PATH, mapOf("path" to before.activeRequest))
                    } else {
                        val pending = before.beginNavigation(target, explicitHome = false, chosenRowKey = null)
                        val id = pending.pending?.id
                        if (id != null) {
                            saveAnchor(before.current?.id)
                            entryOrigin = null
                            vm.updateFilesExplorer(host, scope) { state ->
                                state.beginNavigation(target, explicitHome = false, chosenRowKey = null).confirmListing(id, confirmed)
                            }
                            tick()
                            if (confirmed.requestedPath.isNotBlank()) vm.rememberExplorerRecent(scope, confirmed.resolvedPath)
                            if (host == FilesExplorerHost.Files) vm.rememberPcFolder(confirmed.requestedPath, scope)
                        }
                    }
                }
                clearGo(clearPath = true)
            }
            goErrorRecord != null -> goError = filesErrorKind(offline, goErrorRecord.optInt("_status").takeIf { it > 0 })
            goMalformed -> goError = FilesErrorKind.Other
            offline -> goError = FilesErrorKind.Offline
        }
    }

    fun dismissGo() {
        clearGo()
        if (scope != null) vm.ensureLoaded(loadKey, PC_FILES_PATH, mapOf("path" to vm.filesExplorer(host, scope).value.activeRequest))
    }

    fun submitGo() {
        if (scope == null || goPath.isBlank()) return
        val target = goPath.trim()
        if (vm.filesExplorer(host, scope).value.sameDestination(target, explicitHome = false)) {
            clearGo()
            return
        }
        goProbePath = target
        goStarted = false
        goError = null
        vm.ensureLoaded(loadKey, PC_FILES_PATH, mapOf("path" to target))
    }

    fun navigate(requestedPath: String, explicitHome: Boolean = false, chosenRowKey: String? = null, origin: Rect? = null) {
        if (scope == null) return
        if (goOpen) clearGo()
        val before = vm.filesExplorer(host, scope).value
        if (before.beginNavigation(requestedPath, explicitHome, chosenRowKey) === before) return
        saveAnchor(before.current?.id)
        entryOrigin = origin
        vm.updateFilesExplorer(host, scope) { it.beginNavigation(requestedPath, explicitHome, chosenRowKey) }
    }

    fun openPlace(place: FilesPlace) = navigate(place.path, explicitHome = place.kind == FilesPlaceKind.Home)
    fun openFolder(row: FilesRow, origin: Rect?) = navigate(row.path, chosenRowKey = row.key, origin = origin)
    fun openCrumb(path: String) {
        if (scope == null) return
        if (goOpen) clearGo()
        val before = vm.filesExplorer(host, scope).value
        val jumped = before.jumpToVisited(path, explicitHome = path.isBlank())
        if (jumped != null) {
            if (jumped !== before) {
                saveAnchor(before.current?.id)
                val popped = before.stack.size > jumped.stack.size
                entryOrigin = null
                vm.updateFilesExplorer(host, scope) { state -> state.jumpToVisited(path, explicitHome = path.isBlank()) ?: state }
                if (popped) tick()
            }
        } else navigate(path, explicitHome = path.isBlank())
    }

    fun popFolder() {
        if (scope == null) return
        val before = vm.filesExplorer(host, scope).value
        saveAnchor(before.current?.id)
        val after = before.pop()
        if (after.stack.size < before.stack.size) {
            entryOrigin = null
            vm.updateFilesExplorer(host, scope) { it.pop() }
            tick()
        }
    }

    fun cancelPending() {
        if (scope == null) return
        vm.updateFilesExplorer(host, scope) { it.cancelPending() }
    }

    fun forceLoad() {
        if (scope == null) return
        vm.updateFilesExplorer(host, scope) { it.clearNotice() }
        val state = vm.filesExplorer(host, scope).value
        if (state.pending != null) vm.updateFilesExplorer(host, scope) { it.retryPending() }
        if (client == null) vm.connect(ui.origin)
        else vm.load(loadKey, PC_FILES_PATH, mapOf("path" to state.activeRequest))
    }

    fun handleBack() {
        when {
            imeVisible -> { focus.clearFocus(force = true); keyboard?.hide() }
            goOpen -> dismissGo()
            menuOpen || sortOpen -> { menuOpen = false; sortOpen = false }
            detailVisible -> onDismissDetail()
            explorer.pending != null -> cancelPending()
            explorer.canPop -> popFolder()
            else -> onBackHost?.invoke()
        }
    }

    val showBack = onBackHost != null || explorer.pending != null || explorer.canPop || detailVisible || menuOpen || sortOpen || goOpen
    // 117: Files opened from Settings leaves by the Settings page's own predictive Back once nothing inside it is left to close.
    val leavesPage = host == FilesExplorerHost.Files && onBackHost != null && !imeVisible && !goOpen && !menuOpen && !sortOpen &&
        !detailVisible && explorer.pending == null && !explorer.canPop
    BackHandler(enabled = showBack && !leavesPage) { handleBack() }
    if (onBackHost != null) DialogEscapeHandler(::handleBack)

    val canPredictive = !goOpen && !imeVisible && !menuOpen && !sortOpen && !detailVisible && explorer.pending == null && explorer.canPop
    val navMenu = LocalOpenNavigationMenu.current
    val targetDepth = if (explorer.pending != null) explorer.stack.size + 1 else explorer.stack.size.coerceAtLeast(1)
    val target = FilesSceneState(activeId ?: 0L, targetDepth)

    Box(modifier.testTag(if (host == FilesExplorerHost.Files) "files-content" else "pc-folder-content")) {
        Column(Modifier.fillMaxSize()) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (activeVisit == null) {
                    Column(Modifier.fillMaxSize().padding(16.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            if (onBackHost != null) IconButton(onClick = onBackHost, modifier = Modifier.testTag("files-back")) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, uiText("Back")) }
                            Text(uiText(title), Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.titleLarge)
                        }
                        SettingsSkeletonRows(4, Modifier.padding(top = 12.dp))
                    }
                } else {
                    BeaconSceneSwitch(
                        targetState = target,
                        modifier = Modifier.fillMaxSize(),
                        label = "files-explorer-${host.name}",
                        contentKey = { it.id },
                        direction = { initial, next -> if (next.depth < initial.depth) -1 else 1 },
                        back = if (canPredictive) ({ popFolder() }) else null,
                        startRect = entryOrigin,
                    ) { scene ->
                        val snapshot = (if (scene.id == activeId) liveSnapshot else null)
                            ?: snapshots[scene.id]?.let { s -> s.copy(visit = explorer.stack.firstOrNull { it.id == scene.id } ?: s.visit) }
                        if (snapshot != null) key(scene.id) {
                            FilesScenePage(
                                snapshot = snapshot,
                                isActive = scene.id == activeId,
                                vm = vm,
                                scope = scope,
                                host = host,
                                loadKey = loadKey,
                                allowFiles = allowFiles,
                                title = title,
                                homePath = homePath,
                                is24Hour = is24Hour,
                                editor = editor,
                                recents = recents,
                                projects = vm.dataValue("native-projects"),
                                locale = locale,
                                scopeKey = scopeKey,
                                thumbnailNetwork = thumbnailNetwork,
                                knownFolderCounts = knownFolderCounts,
                                layoutCache = memory.layouts,
                                anchors = anchors,
                                menuOpen = menuOpen && scene.id == activeId,
                                sortOpen = sortOpen && scene.id == activeId,
                                showBack = onBackHost != null || scene.depth > 1,
                                navMenu = navMenu,
                                onMenu = { menuOpen = it },
                                onSortMenu = { sortOpen = it },
                                onBack = ::handleBack,
                                onHome = { navigate("", explicitHome = true) },
                                onPlace = ::openPlace,
                                onCrumb = ::openCrumb,
                                onOpenFolder = ::openFolder,
                                onOpenFile = onOpenFile,
                                onDownload = onDownload,
                                onAsk = onAsk,
                                onCreateFile = onCreateFile,
                                onOpenGo = { listing ->
                                    clearGo()
                                    goPath = listing?.resolvedPath ?: snapshot.visit.resolvedPath
                                    goOpen = true
                                },
                                goOpen = goOpen && scene.id == activeId,
                                goPath = goPath,
                                goWaiting = goOpen && scene.id == activeId && goProbePath != null && goError == null && !goFresh,
                                goError = if (scene.id == activeId) goError else null,
                                goInputTag = if (host == FilesExplorerHost.Picker) "pc-folder-address" else "files-go-path-input",
                                onGoPath = { goPath = it },
                                onSubmitGo = ::submitGo,
                                onDismissGo = ::dismissGo,
                                onRefresh = ::forceLoad,
                                onReconnect = { vm.connect(ui.origin) },
                                onOrder = { next -> if (scope != null) vm.updateFilesExplorer(host, scope) { it.setOrder(next) } },
                                onShowHidden = { show -> if (scope != null) vm.updateFilesExplorer(host, scope) { it.setShowHidden(show) } },
                                onTogglePresentation = { nextMode ->
                                    if (scope != null) {
                                        saveAnchor(snapshot.visit.id)
                                        vm.updateFilesExplorer(host, scope) { it.setPresentation(nextMode) }
                                    }
                                },
                                onAnchor = { id, index, offset -> anchors[id] = index to offset },
                                onCheckpoint = { id -> saveAnchor(id) },
                            )
                        }
                    }
                }
            }
            if (footer != null) {
                Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 12.dp).testTag("files-confirm-region")) {
                    footer(usable?.listing)
                }
            }
        }
        if (overlay != null && usable != null) usable.listing?.let { overlay(it, usable.visit) }
    }
}

@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
private fun FilesScenePage(
    snapshot: FilesPageSnapshot,
    isActive: Boolean,
    vm: BeaconViewModel,
    scope: Scope?,
    host: FilesExplorerHost,
    loadKey: String,
    allowFiles: Boolean,
    title: String,
    homePath: String,
    is24Hour: Boolean,
    editor: EditorState?,
    recents: List<FilesRecent>,
    projects: JSONObject?,
    locale: java.util.Locale,
    scopeKey: String,
    thumbnailNetwork: Boolean,
    knownFolderCounts: List<Pair<String, Int>>,
    layoutCache: MutableMap<FilesLayoutCacheKey, FilesLayout>,
    anchors: MutableMap<Long, Pair<Int, Int>>,
    menuOpen: Boolean,
    sortOpen: Boolean,
    showBack: Boolean,
    navMenu: (() -> Unit)?,
    onMenu: (Boolean) -> Unit,
    onSortMenu: (Boolean) -> Unit,
    onBack: () -> Unit,
    onHome: () -> Unit,
    onPlace: (FilesPlace) -> Unit,
    onCrumb: (String) -> Unit,
    onOpenFolder: (FilesRow, Rect?) -> Unit,
    onOpenFile: (FilesRow, FilesListing, FileVisit) -> Unit,
    onDownload: (FilesRow) -> Unit,
    onAsk: (FilesRow) -> Unit,
    onCreateFile: ((FilesListing, FileVisit) -> Unit)?,
    onOpenGo: (FilesListing?) -> Unit,
    goOpen: Boolean,
    goPath: String,
    goWaiting: Boolean,
    goError: FilesErrorKind?,
    goInputTag: String,
    onGoPath: (String) -> Unit,
    onSubmitGo: () -> Unit,
    onDismissGo: () -> Unit,
    onRefresh: () -> Unit,
    onReconnect: () -> Unit,
    onOrder: (FilesOrder) -> Unit,
    onShowHidden: (Boolean) -> Unit,
    onTogglePresentation: (FileViewMode) -> Unit,
    onAnchor: (Long, Int, Int) -> Unit,
    onCheckpoint: (Long) -> Unit,
) {
    val visit = snapshot.visit
    val tier = rememberMotionTier()
    val density = LocalDensity.current
    val gridState = rememberLazyGridState(visit.scrollIndex, visit.scrollOffset)
    val plural = pluralTextLookup()
    val recentsState = rememberScrollState()
    val listing = snapshot.listing
    val layoutPath = listing?.requestedPath.orEmpty()
    val layoutKey = FilesLayoutCacheKey(visit.id, layoutPath, snapshot.showHidden, snapshot.order, locale.toLanguageTag(), host)
    val seedLayout = remember(visit.id, layoutPath) {
        layoutCache.entries.lastOrNull { it.key.visitId == visit.id && it.key.path == layoutPath }?.value
    }
    var layout by remember(visit.id) { mutableStateOf(seedLayout) }
    LaunchedEffect(listing, snapshot.showHidden, snapshot.order, locale, host) {
        val current = listing
        if (current == null) {
            layout = null
            return@LaunchedEffect
        }
        val next = withContext(Dispatchers.Default) {
            filesLayout(current, snapshot.showHidden, snapshot.order, locale, System.currentTimeMillis(), directoriesOnly = host == FilesExplorerHost.Picker)
        }
        layoutCache.keys.filter { it.visitId == visit.id && it != layoutKey }.forEach { layoutCache.remove(it) }
        layoutCache[layoutKey] = next
        layout = next
    }
    val layoutNow = layout
    val visibleRows = layoutNow?.visibleRows.orEmpty()
    val fresh = snapshot.fresh && listing != null && snapshot.errorRecord == null && !snapshot.offline && snapshot.clientReady && visit.resolvedPath.isNotBlank()
    val listed = listing != null
    val trail = remember(snapshot.listing, visit.resolvedPath, visit.requestedPath) { snapshot.listing?.let { managedFileTrail(it) }.orEmpty() }
    val places = remember(projects, recents, homePath) { filesPlaces(projects, recents, homePath) }
    val headingName = when {
        visit.explicitHome -> uiText("Home")
        visit.resolvedPath.isNotBlank() -> folderLabel(visit.resolvedPath)
        visit.requestedPath.isNotBlank() -> folderLabel(visit.requestedPath)
        host == FilesExplorerHost.Picker -> uiText(title)
        else -> uiText("Files")
    }
    val headingCount = listing?.takeIf { it.requestedPath == visit.requestedPath }?.knownCount
    val headingItems = headingCount?.let { plural("{n} items", it) }
    val headingLabel = if (headingItems != null) uiText("{name}, folder, {items}").replace("{name}", headingName).replace("{items}", headingItems)
        else uiText("{name}, folder").replace("{name}", headingName)
    val headingKnown = headingCount != null || snapshot.errorRecord != null
    val localizedTitle = uiText(title)
    val overline = if (host == FilesExplorerHost.Picker) localizedTitle else uiText("Files")
    val sharedKey = visit.parentVisitId?.let { parent -> visit.chosenRowKey?.let { row -> filesSharedKey(host, scopeKey, parent, row) } }

    LaunchedEffect(visit.id, gridState, isActive) {
        if (isActive) snapshotFlow { gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset }.distinctUntilChanged().collect { onAnchor(visit.id, it.first, it.second) }
    }
    DisposableEffect(visit.id) { onDispose { onCheckpoint(visit.id) } }

    val hasError = snapshot.errorRecord != null
    val errorKind = snapshot.errorRecord?.let {
        filesErrorKind(snapshot.offline, it.optInt("_status").takeIf { status -> status > 0 })
    }
    val savedAt = listing?.savedAt
    val scrolled by remember(visit.id) { derivedStateOf { gridState.firstVisibleItemIndex > 0 } }
    var shelfOpen by remember(visit.id) { mutableStateOf(false) }
    LaunchedEffect(scrolled) { if (!scrolled) shelfOpen = false }

    // A page looks the same whether it is active or not; an inactive one only takes no touches.
    BoxWithConstraints(Modifier.fillMaxSize().then(if (isActive) Modifier else Modifier.touchInert())) {
        val gridWidth = maxWidth - 24.dp
        // A tile holds a name of ten letters; where no two such tiles fit side by side, the folder is a list.
        val tileMin = maxOf(112.dp, widestLabelWidth(listOf("onboarding"), LocalTextStyle.current) + 20.dp)
        val tiles = ((gridWidth + 10.dp) / (tileMin + 10.dp)).toInt()
        val displayMode = (visit.presentation ?: layoutNow?.defaultMode)?.takeIf { tiles > 1 } ?: FileViewMode.List
        val compactHeader = host == FilesExplorerHost.Picker || with(density) { maxWidth.roundToPx() <= FILES_LIST_WIDTH_DP.dp.roundToPx() }
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 6.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (showBack) IconButton(onClick = onBack, modifier = Modifier.testTag("files-back")) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, uiText("Back")) }
                else if (navMenu != null) IconButton(onClick = navMenu, modifier = Modifier.testTag("navigation-toggle")) { NavigationIcon() }
                if (sharedKey != null) FolderFace(Modifier.padding(horizontal = 6.dp).size(38.dp).beaconShared(sharedKey))
                Column(Modifier.weight(1f).padding(horizontal = 6.dp).semantics { isTraversalGroup = true }) {
                    // At the top folder the title already says it.
                    if (!overline.equals(headingName, ignoreCase = true)) Text(overline, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    BoxWithConstraints { FileName(
                        headingName,
                        Modifier.semantics {
                            heading()
                            contentDescription = if (headingKnown) headingLabel else headingName
                            if (headingKnown) liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
                        }.testTag(if (host == FilesExplorerHost.Files) "files-heading" else "pc-folder-heading"),
                        MaterialTheme.typography.titleLarge, constraints.maxWidth,
                    ) }
                }
                if (!compactHeader) {
                    IconButton(onClick = onRefresh) { Icon(Icons.Rounded.Refresh, uiText("Refresh files")) }
                    if (allowFiles || host == FilesExplorerHost.Picker) IconButton(
                        onClick = { onTogglePresentation(if (displayMode == FileViewMode.Grid) FileViewMode.List else FileViewMode.Grid) },
                        enabled = listing != null && tiles > 1,
                        modifier = Modifier.testTag("files-view-toggle"),
                    ) { Icon(if (displayMode == FileViewMode.Grid) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView, uiText(if (displayMode == FileViewMode.Grid) "List view" else "Grid view")) }
                }
                Box {
                    IconButton(onClick = { onMenu(true) }, modifier = Modifier.testTag("files-menu")) { Icon(Icons.Rounded.MoreVert, uiText("File actions")) }
                    GlassDropdownMenu(menuOpen, { onMenu(false) }) {
                        if (compactHeader) DropdownMenuItem(
                            { Text(uiText("Refresh files")) },
                            { onMenu(false); onRefresh() },
                            Modifier.testTag("files-refresh"),
                            leadingIcon = { Icon(Icons.Rounded.Refresh, null) },
                        )
                        if (allowFiles) DropdownMenuItem(
                            { Text(uiText("New file")) },
                            { onMenu(false); if (fresh && listing != null) onCreateFile?.invoke(listing, visit) },
                            Modifier.testTag("files-new-file"),
                            leadingIcon = { Icon(Icons.AutoMirrored.Rounded.NoteAdd, null) },
                            enabled = fresh && listing != null,
                        )
                        if (listing == null || listing.canChangePath) DropdownMenuItem(
                            { Text(uiText("Go to path")) },
                            { onMenu(false); onOpenGo(listing) },
                            Modifier.testTag("files-go-to-path"),
                            enabled = fresh && listing != null,
                            leadingIcon = { Icon(Icons.Rounded.ChevronRight, null) },
                        )
                        if (compactHeader && (allowFiles || host == FilesExplorerHost.Picker)) DropdownMenuItem(
                            { Text(uiText(if (displayMode == FileViewMode.Grid) "List view" else "Grid view")) },
                            { onMenu(false); onTogglePresentation(if (displayMode == FileViewMode.Grid) FileViewMode.List else FileViewMode.Grid) },
                            Modifier.testTag("files-view-toggle"),
                            leadingIcon = { Icon(if (displayMode == FileViewMode.Grid) Icons.AutoMirrored.Rounded.ViewList else Icons.Rounded.GridView, null) },
                            enabled = listing != null && tiles > 1,
                        )
                        if (allowFiles || host == FilesExplorerHost.Picker) DropdownMenuItem(
                            { Text(uiText(if (host == FilesExplorerHost.Picker) "Show hidden folders" else "Show hidden files")) },
                            { onMenu(false); onShowHidden(!snapshot.showHidden) },
                            Modifier.testTag("files-show-hidden").semantics { role = Role.Checkbox; toggleableState = ToggleableState(snapshot.showHidden) },
                            leadingIcon = { if (snapshot.showHidden) Icon(Icons.Rounded.VisibilityOff, null) else Spacer(Modifier.size(24.dp)) },
                        )
                    }
                }
            }

            val noticeText = snapshot.notice?.let { filesNoticeMessage(it) }
            if (listing != null && (snapshot.offline || hasError || noticeText != null)) {
                val savedCopy = uiText("Showing a saved copy{date}").replace("{date}", savedAt?.let { " · " + chatListTime(it, locale = locale, is24Hour = is24Hour) }.orEmpty())
                val message = when {
                    snapshot.offline || errorKind == FilesErrorKind.Offline -> savedCopy
                    errorKind != null -> filesErrorMessage(errorKind)
                    else -> noticeText.orEmpty()
                }
                if (message.isNotBlank()) Box(Modifier.padding(horizontal = 12.dp).testTag("files-notice")) {
                    Glass(Modifier.fillMaxWidth()) {
                        FilesRecoveryRow(message, filesRecovery(snapshot.offline, errorKind, snapshot.notice), visit, onReconnect, onRefresh, onHome)
                    }
                }
            }

            if (!goOpen) {
                if (!scrolled || shelfOpen) {
                    Column(Modifier.fillMaxWidth().testTag("files-places")) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(uiText("Places"), Modifier.weight(1f), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            if (scrolled) TextButton(onClick = { shelfOpen = false }, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Hide")) }
                        }
                        PlacesShelf(places, visit, snapshot.offline, onPlace, recentsState)
                    }
                } else {
                    TextButton(onClick = { shelfOpen = true }, modifier = Modifier.padding(horizontal = 12.dp).heightIn(min = 48.dp).testTag("files-places-compact")) {
                        Icon(Icons.Rounded.Home, null); Text(uiText("Places"), Modifier.padding(start = 6.dp))
                    }
                }
            }

            // The folders above this one, whose name is the title. A lone Home chip is no trail: Places already offers Home.
            if (trail.size > 1) Box {
                FileTrailRow(remember(trail) { trail.dropLast(1) }, onCrumb)
            }

            if (goOpen) {
                val errorText = goError?.let { filesErrorMessage(it) }.orEmpty()
                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("files-go-panel"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    var typed by rememberTyped(goPath)
                    OutlinedTextField(
                        value = typed,
                        onValueChange = { typed = it; onGoPath(it) },
                        modifier = Modifier.fillMaxWidth().testTag(goInputTag),
                        label = { Text(uiText("Computer folder path")) },
                        singleLine = true,
                        enabled = !goWaiting,
                        textStyle = LocalTextStyle.current.copy(textDirection = androidx.compose.ui.text.style.TextDirection.Ltr),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                        if (goWaiting) GoldThread(true, Modifier.weight(1f), testTag = "files-go-progress")
                        TextButton(onClick = onDismissGo, modifier = Modifier.heightIn(min = 48.dp)) { Text(uiText("Cancel")) }
                        TextButton(onClick = onSubmitGo, enabled = goPath.isNotBlank() && !goWaiting, modifier = Modifier.heightIn(min = 48.dp).testTag("files-go-submit")) { Text(uiText("Go")) }
                    }
                    if (errorText.isNotBlank()) Text(errorText, Modifier.semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }.testTag("files-go-error"), color = MaterialTheme.colorScheme.error)
                }
            }

            if (!goOpen) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    AssistChip(
                        onClick = { onSortMenu(true) },
                        enabled = listing != null,
                        label = { Text(uiText("Sort by") + ": " + filesOrderLabel(snapshot.order)) },
                        colors = plainChipColors(),
                        modifier = Modifier.heightIn(min = 48.dp).testTag("files-sort"),
                    )
                    GlassDropdownMenu(sortOpen, { onSortMenu(false) }) {
                        FilesOrder.entries.forEach { order -> DropdownMenuItem(
                            { Text(filesOrderLabel(order)) },
                            { onSortMenu(false); onOrder(order) },
                            Modifier.testTag("files-sort:${order.name}"),
                        ) }
                    }
                }
            }

            Box(Modifier.weight(1f).fillMaxWidth()) {
            if (listing == null) {
                when {
                    errorKind != null || snapshot.offline -> Column(Modifier.fillMaxSize().padding(16.dp).testTag("files-error-state")) {
                        Glass(Modifier.fillMaxWidth()) {
                            FilesRecoveryRow(
                                filesErrorMessage(errorKind ?: FilesErrorKind.Offline),
                                filesRecovery(snapshot.offline, errorKind, null),
                                visit, onReconnect, onRefresh, onHome,
                            )
                        }
                    }
                    snapshot.slow -> Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                        SettingsSkeletonRows(4)
                        Text(uiText("Still opening..."), Modifier.padding(top = 16.dp).testTag("files-still-opening").semantics { liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite })
                    }
                    else -> Glass(Modifier.fillMaxWidth().padding(16.dp)) { SettingsSkeletonRows(4) }
                }
            } else if (layoutNow == null) {
                Glass(Modifier.fillMaxWidth().padding(16.dp)) { SettingsSkeletonRows(4) }
            } else if (visibleRows.isEmpty()) {
                val noSubfolders = host == FilesExplorerHost.Picker && listing.rows.none { it.folder }
                val hiddenOnly = layoutNow?.hiddenOnly == true
                when {
                    noSubfolders -> EmptyState(uiText("No subfolders"), "", Icons.Rounded.Folder)
                    hiddenOnly -> EmptyState(
                        uiText("Only hidden items here"),
                        if (host == FilesExplorerHost.Picker) uiText("Only hidden folders here. Show hidden folders to see them.") else "",
                        Icons.Rounded.VisibilityOff,
                        action = uiText("Show hidden files"),
                        onAction = { onShowHidden(true) },
                    )
                    allowFiles && listing.rows.isEmpty() -> EmptyState(
                        uiText("This folder is empty"),
                        "",
                        Icons.Rounded.Folder,
                        action = if (fresh && onCreateFile != null) uiText("Create file") else "",
                        onAction = { if (fresh && listing != null) onCreateFile?.invoke(listing, visit) },
                    )
                    else -> EmptyState(uiText(if (allowFiles) "This folder is empty" else "No subfolders"), "", Icons.Rounded.Folder)
                }
            } else {
                val listKey = if (displayMode == FileViewMode.Grid) "files-grid" else "files-list"
                val columns = if (displayMode == FileViewMode.Grid) tiles else 1
                // The words' room: a tile without its padding, or a row without its picture, its button and the space around them.
                val nameWidth = with(density) { (if (displayMode == FileViewMode.Grid) (gridWidth + 10.dp) / columns - 30.dp else gridWidth - 128.dp).toPx().toInt() }
                val gridItems = remember(layoutNow) {
                    buildList<FilesGridItem> {
                        layoutNow?.sections?.forEach { section ->
                            if (section.kind != FilesGroupKind.All) add(FilesGridItem.Heading(section))
                            val files = section.rows.any { !it.folder }
                            section.rows.forEach { add(FilesGridItem.Entry(it, files)) }
                        }
                    }
                }
                val lastMode = remember(visit.id) { arrayOf(displayMode) }
                // A switched view is a new list, so no name slides over another. It rises in like a folder seen for the first time; one that Back returns to stands still.
                key(displayMode) {
                    val rises = remember { tier == MotionTier.Full && (seedLayout == null || lastMode[0] != displayMode) }
                    SideEffect { lastMode[0] = displayMode }
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(columns),
                        state = gridState,
                        modifier = Modifier.fillMaxSize().then(if (rises) Modifier.beaconStagger(0) else Modifier).testTag(listKey),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 2.dp, bottom = if (allowFiles) 88.dp else 16.dp),
                        verticalArrangement = Arrangement.spacedBy(if (displayMode == FileViewMode.Grid) 10.dp else 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(gridItems, key = { it.key }, span = { item -> if (item is FilesGridItem.Heading) GridItemSpan(maxLineSpan) else GridItemSpan(1) }) { item ->
                            val placement = if (tier.moments()) Modifier.animateItem(placementSpec = BeaconMotion.standard(BeaconMotion.Standard), fadeInSpec = null, fadeOutSpec = null) else Modifier
                            when (item) {
                                is FilesGridItem.Heading -> Text(
                                    filesGroupLabel(item.section.kind),
                                    Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 2.dp).then(placement).semantics { heading() },
                                    style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                is FilesGridItem.Entry -> {
                                    val row = item.row
                                    val sourceKey = if (row.folder && row.available) row.key else null
                                    val shared = if (sourceKey != null) filesSharedKey(host, scopeKey, visit.id, sourceKey) else null
                                    val folderItems = if (row.folder && row.available) knownFolderCounts.firstOrNull { sameFileLocation(it.first, row.path) }?.second?.let { plural("{n} items", it) } else null
                                    if (displayMode == FileViewMode.Grid) FilesEntryTile(
                                        row = row, nameWidth = nameWidth, besideFiles = item.besideFiles, is24Hour = is24Hour, selected = editor?.scope == scope && editor?.row?.key == row.key,
                                        fresh = fresh, listed = listed, thumbnailNetwork = thumbnailNetwork, scope = scope, vm = vm,
                                        folderItems = folderItems,
                                        placement = placement, sharedKey = shared,
                                        onOpen = { bounds -> if (row.folder) onOpenFolder(row, bounds) else if (listed && row.available && listing != null) onOpenFile(row, listing, visit) },
                                        onDownload = { onDownload(row) }, onAsk = { onAsk(row) },
                                    ) else FilesEntryRow(
                                        row = row, nameWidth = nameWidth, is24Hour = is24Hour, selected = editor?.scope == scope && editor?.row?.key == row.key,
                                        fresh = fresh, listed = listed, thumbnailNetwork = thumbnailNetwork, scope = scope, vm = vm,
                                        folderItems = folderItems,
                                        placement = placement, sharedKey = shared,
                                        onOpen = { bounds -> if (row.folder) onOpenFolder(row, bounds) else if (listed && row.available && listing != null) onOpenFile(row, listing, visit) },
                                        onDownload = { onDownload(row) }, onAsk = { onAsk(row) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            if (isActive && listing != null && snapshot.refreshing) GoldThread(true, Modifier.fillMaxWidth().align(Alignment.TopCenter), testTag = "files-refreshing")
            }
        }
    }
}

@Composable
private fun PlacesShelf(
    places: List<FilesPlace>,
    visit: FileVisit,
    offline: Boolean,
    onPlace: (FilesPlace) -> Unit,
    scroll: androidx.compose.foundation.ScrollState,
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 12.dp, vertical = 2.dp).testTag("files-places-row"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        var recentLabelShown = false
        fun open(place: FilesPlace) = when (place.kind) {
            FilesPlaceKind.Home -> visit.explicitHome
            FilesPlaceKind.Project, FilesPlaceKind.Recent -> !visit.explicitHome && (sameFileLocation(place.path, visit.requestedPath) || sameFileLocation(place.path, visit.resolvedPath))
        }
        // The open folder is the title, not one to go back to.
        places.filterNot { it.kind == FilesPlaceKind.Recent && open(it) }.forEach { place ->
            if (place.kind == FilesPlaceKind.Recent && !recentLabelShown) {
                recentLabelShown = true
                Text(uiText("Recent folders"), Modifier.padding(start = 8.dp), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val shape = RoundedCornerShape(BeaconCorners.Field)
            Surface(
                onClick = { onPlace(place) },
                enabled = !offline || place.kind == FilesPlaceKind.Home,
                shape = shape,
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, if (open(place)) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.heightIn(min = 48.dp).semantics { selected = open(place) }.testTag("files-place:${place.kind.name}:${place.path}"),
            ) {
                Row(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (place.kind == FilesPlaceKind.Home) Icon(Icons.Rounded.Home, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                    Text(if (place.kind == FilesPlaceKind.Home) uiText("Home") else place.label, style = LocalTextStyle.current.contentDirection(), maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

/** A file's or folder's name, never broken inside a word: one line cut in the middle, or, with [wordsWidth] pixels of room, two. */
@Composable
internal fun FileName(name: String, modifier: Modifier = Modifier, style: TextStyle = LocalTextStyle.current, wordsWidth: Int = 0, minLines: Int = 1) {
    val drawn = style.contentDirection()
    if (wordsWidth == 0) return Text(name, modifier, style = drawn, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
    val measurer = rememberTextMeasurer(0)
    val lines = remember(name, wordsWidth, drawn, measurer) { fileNameLines(name) { measurer.measure(it, drawn, softWrap = false).size.width <= wordsWidth } }
    // TalkBack reads the name itself, without the break and the cut.
    Text(lines, modifier.semantics { text = AnnotatedString(name) }, style = drawn, softWrap = false, minLines = minLines, maxLines = 2)
}

@Composable
private fun FolderFace(modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(BeaconCorners.Field)
    Box(
        modifier.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHighest).border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = .45f), shape),
        contentAlignment = Alignment.Center,
    ) { Icon(Icons.Rounded.Folder, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.fillMaxSize(.62f)) }
}

@Composable
private fun filesEntryFacts(
    row: FilesRow,
    is24Hour: Boolean,
    folderItems: String?,
    listed: Boolean,
): FilesEntryFacts {
    val context = LocalContext.current
    val file = remember(row.key, row.modifiedMillis, row.size) { row.toJson() }
    val label = filesEntryLabel(row, context, is24Hour, folderItems)
    val duration = row.modifiedMillis?.takeIf { it > 0 }?.let { chatListTime(it, locale = uiLocale(), is24Hour = is24Hour) }.orEmpty()
    val type = when {
        row.brokenLink -> uiText("Broken symbolic link")
        !row.available -> uiText("Unavailable")
        row.folder -> uiText("Folder")
        else -> localizedFileType(row.name)
    }
    return FilesEntryFacts(file, label, row.available && (row.folder || listed), duration, type, context)
}

private data class FilesEntryFacts(
    val file: JSONObject,
    val label: String,
    val canOpen: Boolean,
    val duration: String,
    val type: String,
    val context: android.content.Context,
)

@Composable
private fun FilesEntryRow(
    row: FilesRow,
    nameWidth: Int,
    is24Hour: Boolean,
    selected: Boolean,
    fresh: Boolean,
    listed: Boolean,
    thumbnailNetwork: Boolean,
    scope: Scope?,
    vm: BeaconViewModel,
    folderItems: String?,
    placement: Modifier,
    sharedKey: String?,
    onOpen: (Rect) -> Unit,
    onDownload: () -> Unit,
    onAsk: () -> Unit,
) {
    val facts = filesEntryFacts(row, is24Hour, folderItems, listed)
    var bounds by remember(row.key) { mutableStateOf(Rect.Zero) }
    val shape = if (row.folder) RoundedCornerShape(topStart = BeaconCorners.Card, topEnd = BeaconCorners.Card, bottomStart = BeaconCorners.Chip, bottomEnd = BeaconCorners.Chip) else RoundedCornerShape(BeaconCorners.Card)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val tier = rememberMotionTier()
    val scale by animateFloatAsState(if (pressed && tier.moments()) .985f else 1f, animationSpec = if (tier.moments()) BeaconMotion.standard(BeaconMotion.Quick) else snap(), label = "files-row-press")
    val detail = listOf(facts.type, row.size?.takeIf { !row.folder }?.let { Formatter.formatShortFileSize(facts.context, it) }.orEmpty(), facts.duration).filter { it.isNotBlank() }.joinDots()
    GlassPanel(Modifier.fillMaxWidth().then(placement).onGloballyPositioned { bounds = it.boundsInRoot() }, shape = shape, material = if (row.folder) GlassMaterial.Regular else GlassMaterial.Thin, blur = false) {
        Row(Modifier.fillMaxWidth().heightIn(min = 64.dp), verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).heightIn(min = 64.dp).testTag("file-list:${row.path}").graphicsLayer { scaleX = scale; scaleY = scale }
                    .clickable(interactionSource = interaction, indication = null, enabled = facts.canOpen, role = Role.Button, onClickLabel = uiText("Open"), onClick = { onOpen(bounds) })
                    .semantics(mergeDescendants = true) { contentDescription = facts.label; if (selected) this.selected = true },
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.padding(start = 12.dp), contentAlignment = Alignment.Center) {
                    if (row.folder) FolderFace(Modifier.size(44.dp).then(if (sharedKey != null) Modifier.beaconShared(sharedKey) else Modifier))
                    else if (row.available && isImageFileName(row.name) && scope != null) FileThumbnail(vm, scope, facts.file, Modifier.size(44.dp).clip(MaterialTheme.shapes.small), allowNetwork = fresh && thumbnailNetwork)
                    else SettingsIconTile(if (row.folder) Icons.Rounded.Folder else fileCategoryGlyph(receivedFileCategory(row.name)), tint = if (row.folder) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Column(Modifier.weight(1f).padding(horizontal = 12.dp, vertical = 8.dp)) {
                    FileName(row.name, wordsWidth = nameWidth)
                    if (detail.isNotBlank()) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (LocalDensity.current.fontScale > 1f) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (row.available && !row.folder && listed) FileActions(facts.file, onDownload, onAsk, accessibleName = row.name)
            else if (row.folder && row.available) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.padding(horizontal = 12.dp).size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun FilesEntryTile(
    row: FilesRow,
    nameWidth: Int,
    besideFiles: Boolean,
    is24Hour: Boolean,
    selected: Boolean,
    fresh: Boolean,
    listed: Boolean,
    thumbnailNetwork: Boolean,
    scope: Scope?,
    vm: BeaconViewModel,
    folderItems: String?,
    placement: Modifier,
    sharedKey: String?,
    onOpen: (Rect) -> Unit,
    onDownload: () -> Unit,
    onAsk: () -> Unit,
) {
    val facts = filesEntryFacts(row, is24Hour, folderItems, listed)
    var bounds by remember(row.key) { mutableStateOf(Rect.Zero) }
    val shape = if (row.folder) RoundedCornerShape(topStart = BeaconCorners.Card, topEnd = BeaconCorners.Card, bottomStart = 7.dp, bottomEnd = 7.dp) else RoundedCornerShape(BeaconCorners.Card)
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val tier = rememberMotionTier()
    val scale by animateFloatAsState(if (pressed && tier.moments()) .985f else 1f, animationSpec = if (tier.moments()) BeaconMotion.standard(BeaconMotion.Quick) else snap(), label = "files-tile-press")
    val detail = listOf(facts.type, facts.duration).filter { it.isNotBlank() }.joinToString("\n")
    GlassPanel(Modifier.fillMaxWidth().then(placement).onGloballyPositioned { bounds = it.boundsInRoot() }, shape = shape, material = if (row.folder) GlassMaterial.Regular else GlassMaterial.Thin, blur = false) {
        Column(Modifier.fillMaxWidth()) {
            Column(
                Modifier.fillMaxWidth().testTag("file-grid:${row.path}").graphicsLayer { scaleX = scale; scaleY = scale }
                    .clickable(interactionSource = interaction, indication = null, enabled = facts.canOpen, role = Role.Button, onClickLabel = uiText("Open"), onClick = { onOpen(bounds) })
                    .semantics(mergeDescendants = true) { contentDescription = facts.label; if (selected) this.selected = true }.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.medium), contentAlignment = Alignment.Center) {
                    if (row.folder) FolderFace(Modifier.size(64.dp).then(if (sharedKey != null) Modifier.beaconShared(sharedKey) else Modifier))
                    else if (row.available && isImageFileName(row.name) && scope != null) FileThumbnail(vm, scope, facts.file, Modifier.fillMaxSize(), allowNetwork = fresh && thumbnailNetwork)
                    else SettingsIconTile(if (row.folder) Icons.Rounded.Folder else fileCategoryGlyph(receivedFileCategory(row.name)), tint = if (row.folder) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant, size = 48.dp)
                }
                // Every tile keeps the room of two lines, so the tiles of a row are of one height.
                FileName(row.name, Modifier.twoLineBox(LocalTextStyle.current), wordsWidth = nameWidth, minLines = 2)
                Text(detail, Modifier.twoLineBox(MaterialTheme.typography.labelSmall), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, minLines = 2, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (row.available && !row.folder && listed) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                FileActions(facts.file, onDownload, onAsk, accessibleName = row.name)
            } else if (besideFiles) Spacer(Modifier.height(48.dp))
        }
    }
}

/**
 * The room two lines of [style] take in the app's own font. Compose adds the pixels a fallback font's taller line asks for so no glyph is cut,
 * which made the one tile of a row drawn in another script stand taller than its neighbours; here the extra spills into the tile's gaps
 * instead, and the words are centred in the room their neighbours keep.
 */
@Composable
private fun Modifier.twoLineBox(style: TextStyle): Modifier {
    val measurer = rememberTextMeasurer(0)
    val density = LocalDensity.current
    val height = remember(measurer, style, density) { measurer.measure("Ag\nAg", style, softWrap = false, maxLines = 2, density = density).size.height }
    return then(Modifier.layout { measurable, constraints ->
        val text = measurable.measure(constraints.copy(minHeight = 0))
        layout(text.width, height) { text.place(0, (height - text.height) / 2) }
    })
}

@Composable
private fun localizedFileType(name: String): String {
    val raw = receivedFileType(name)
    return if (raw == "File") uiText("File") else raw
}

@Composable
private fun filesEntryLabel(row: FilesRow, context: android.content.Context, is24Hour: Boolean, folderItems: String? = null): String {
    val name = row.name
    if (row.brokenLink) return uiText("{name}, {state}").replace("{name}", name).replace("{state}", uiText("Broken symbolic link"))
    if (!row.available) return uiText("{name}, {state}").replace("{name}", name).replace("{state}", uiText("Unavailable"))
    if (row.folder) return if (folderItems != null) {
        uiText("{name}, folder, {items}, Open").replace("{name}", name).replace("{items}", folderItems)
    } else uiText("{name}, folder, Open").replace("{name}", name)
    val type = localizedFileType(name)
    val size = row.size?.let { Formatter.formatShortFileSize(context, it) }
    return if (size != null) uiText("{name}, {type}, {size}, Open").replace("{name}", name).replace("{type}", type).replace("{size}", size)
    else uiText("{name}, {type}, Open").replace("{name}", name).replace("{type}", type)
}

@Composable
private fun filesOrderLabel(order: FilesOrder): String = when (order) {
    FilesOrder.Name -> uiText("Name")
    FilesOrder.Kind -> uiText("Kind")
    FilesOrder.RecentlyModified -> uiText("Recently modified")
    FilesOrder.Size -> uiText("Size")
}

@Composable
private fun filesGroupLabel(kind: FilesGroupKind): String = when (kind) {
    FilesGroupKind.All -> ""
    FilesGroupKind.Folders -> uiText("Folders")
    FilesGroupKind.Images -> uiText("Images")
    FilesGroupKind.Pdfs -> uiText("PDFs")
    FilesGroupKind.Documents -> uiText("Documents")
    FilesGroupKind.Spreadsheets -> uiText("Spreadsheets")
    FilesGroupKind.Presentations -> uiText("Presentations")
    FilesGroupKind.Archives -> uiText("Archives")
    FilesGroupKind.Audio -> uiText("Audio")
    FilesGroupKind.Video -> uiText("Video")
    FilesGroupKind.Text -> uiText("Text")
    FilesGroupKind.Apps -> uiText("Apps")
    FilesGroupKind.Other -> uiText("Other")
    FilesGroupKind.Today -> uiText("Today")
    FilesGroupKind.ThisWeek -> uiText("This week")
    FilesGroupKind.Earlier -> uiText("Earlier")
    FilesGroupKind.OverTenMib -> uiText("Over 10 MB")
    FilesGroupKind.OneToTenMib -> uiText("1-10 MB")
    FilesGroupKind.UnderOneMib -> uiText("Under 1 MB")
    FilesGroupKind.Unknown -> uiText("Unknown")
}

private enum class FilesRecovery { None, Retry, Home, Reconnect }

private fun filesRecovery(offline: Boolean, errorKind: FilesErrorKind?, notice: FilesNotice?): FilesRecovery = when {
    offline || errorKind == FilesErrorKind.Offline -> FilesRecovery.Reconnect
    errorKind == FilesErrorKind.Denied || errorKind == FilesErrorKind.NotAFolder || errorKind == FilesErrorKind.Missing -> FilesRecovery.Home
    errorKind == FilesErrorKind.TooLarge -> FilesRecovery.None
    errorKind != null -> FilesRecovery.Retry
    notice == FilesNotice.Forbidden || notice == FilesNotice.NotAFolder || notice == FilesNotice.MissingAtRoot -> FilesRecovery.Home
    else -> FilesRecovery.None
}

@Composable
private fun FilesRecoveryRow(message: String, recovery: FilesRecovery, visit: FileVisit, onReconnect: () -> Unit, onRefresh: () -> Unit, onHome: () -> Unit) {
    // Reading again waits for the app's own offline bar, as on every page; Home does not need the line.
    val bar = LocalOfflineBannerShown.current
    val action: (() -> Unit)? = when (recovery) {
        FilesRecovery.Reconnect -> onReconnect.takeUnless { bar }
        FilesRecovery.Home -> if (visit.requestedPath.isBlank()) onRefresh else onHome
        FilesRecovery.Retry -> onRefresh.takeUnless { bar }
        FilesRecovery.None -> null
    }
    val label = when (recovery) {
        FilesRecovery.Reconnect -> uiText("Reconnect")
        FilesRecovery.Home -> uiText("Home")
        else -> uiText("Retry")
    }
    SettingsErrorRow(message, action, label, retryTestTag = if (recovery == FilesRecovery.Home) "files-error-home" else "files-error-retry")
}

@Composable
private fun filesErrorMessage(kind: FilesErrorKind): String = when (kind) {
    FilesErrorKind.Offline -> uiText("Reconnect to Hermes")
    FilesErrorKind.Missing -> uiText("This folder is no longer available.")
    FilesErrorKind.NotAFolder -> uiText("That path isn't a folder.")
    FilesErrorKind.Denied -> uiText("You don't have access to this folder.")
    FilesErrorKind.TooLarge -> uiText("This folder is too large to show here.")
    FilesErrorKind.Other -> uiText("Couldn't load this folder. Try again.")
}

@Composable
private fun filesNoticeMessage(notice: FilesNotice): String = when (notice) {
    FilesNotice.MissingShown -> uiText("That folder is no longer available. Showing the nearest folder.")
    FilesNotice.MissingAtRoot -> filesErrorMessage(FilesErrorKind.Missing)
    FilesNotice.Forbidden -> filesErrorMessage(FilesErrorKind.Denied)
    FilesNotice.NotAFolder -> filesErrorMessage(FilesErrorKind.NotAFolder)
}

private fun filesSharedKey(host: FilesExplorerHost, scopeKey: String, parentVisitId: Long, rowKey: String): String =
    "files-shared:${host.name}:$scopeKey:$parentVisitId:$rowKey"
