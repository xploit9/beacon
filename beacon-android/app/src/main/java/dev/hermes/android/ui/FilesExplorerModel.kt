package dev.hermes.android.ui

import dev.hermes.android.phone.joinDots

import dev.hermes.android.core.FileCategory
import dev.hermes.android.core.receivedFileCategory
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import org.json.JSONObject
import java.text.Collator
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/** The two independent explorers: the full Files page and the project folder picker. */
internal enum class FilesExplorerHost { Files, Picker }

/** One validated row. [key] includes the alias name, so two shortcuts to one path stay distinct. */
internal data class FilesRow(
    val key: String,
    val name: String,
    val path: String,
    val folder: Boolean,
    val brokenLink: Boolean,
    val available: Boolean,
    val size: Long?,
    val modifiedMillis: Long?,
)

/** The existing file actions/editor/thumbnail helpers still take the server row's JSON shape. */
internal fun FilesRow.toJson(): JSONObject = JSONObject().put("name", name).put("path", path)
    .put("is_directory", folder).put("broken_link", brokenLink).apply {
        size?.let { put("size", it) }
        modifiedMillis?.let { put("mtime", it) }
    }

/** A complete answer for one request, validated and detached from the live JSON object. */
internal data class FilesListing(
    val requestedPath: String,
    val resolvedPath: String,
    val parentPath: String?,
    val root: String,
    val canChangePath: Boolean,
    val rows: List<FilesRow>,
    val returnedCount: Int,
    val complete: Boolean,
    val stale: Boolean,
    val savedAt: Long?,
) {
    val knownCount: Int? get() = returnedCount.takeIf { complete }
}

/** Turns a Hermes folder answer into immutable rows. Missing path/entries is not an empty folder. */
internal fun parseFileListing(record: JSONObject?, requestedPath: String): FilesListing? {
    if (record == null) return null
    if (record.has("_requested_path") && record.opt("_requested_path") != requestedPath) return null
    val resolved = (record.opt("path") as? String)?.takeIf(String::isNotBlank) ?: return null
    val entries = record.optJSONArray("entries") ?: return null
    var complete = true
    val rows = mutableListOf<FilesRow>()
    val seen = mutableSetOf<String>()
    for (index in 0 until entries.length()) {
        val row = entries.optJSONObject(index)
        val name = (row?.opt("name") as? String)?.takeIf(String::isNotBlank)
        if (row == null || name == null) {
            complete = false
            continue
        }
        val path = (row.opt("path") as? String).orEmpty()
        val broken = row.optBoolean("broken_link")
        val modified = fileModifiedMillis(row).takeIf { it > 0 }
        val key = fileRowKey(row)
        if (!seen.add(key)) continue
        rows += FilesRow(
            key = key,
            name = name,
            path = path,
            folder = row.optBoolean("is_directory"),
            brokenLink = broken,
            available = !broken && path.isNotBlank(),
            size = fileSize(row),
            modifiedMillis = modified,
        )
    }
    val root = listOf("locked_root", "root")
        .firstNotNullOfOrNull { key -> (record.opt(key) as? String)?.takeIf(String::isNotBlank) }
        ?: fileBreadcrumbs(resolved).firstOrNull()?.path.orEmpty()
    val parent = (record.opt("parent") as? String)?.takeIf(String::isNotBlank)
    return FilesListing(
        requestedPath = requestedPath,
        resolvedPath = resolved,
        parentPath = parent,
        root = root,
        canChangePath = record.optBoolean("can_change_path"),
        rows = rows,
        returnedCount = entries.length(),
        complete = complete,
        stale = record.optBoolean("_stale"),
        savedAt = record.optLong("_cached_at").takeIf { it > 0 },
    )
}

private fun fileSize(row: JSONObject): Long? {
    if (row.isNull("size")) return null
    val value = row.opt("size") ?: return null
    val number = when (value) {
        is Number -> value.toDouble().takeIf(Double::isFinite)?.toLong()
        is String -> value.toDoubleOrNull()?.takeIf(Double::isFinite)?.toLong()
        else -> null
    }
    return number?.takeIf { it >= 0 }
}

/** A file's name on at most two lines, broken only after a . - _ or a space, else cut in the middle. Its ending always stands whole. [fits] measures one line. */
internal fun fileNameLines(name: String, fits: (String) -> Boolean): String {
    if (fits(name)) return name
    // From the third letter on, so a hidden file's dot is no line of its own.
    val first = name.take((2 until name.length).lastOrNull { name[it - 1] in ".-_ " && fits(name.take(it)) } ?: 0)
    val rest = name.drop(first.length)
    val ending = rest.substringAfterLast('.', "").takeIf { it.length in 1..8 }?.let { ".$it" }.orEmpty()
    val stem = rest.removeSuffix(ending)
    fun cut(kept: Int) = if (kept == stem.length) rest
        else stem.take((kept + 1) / 2).trimEnd(Char::isHighSurrogate) + "…" + stem.takeLast(kept / 2).trimStart(Char::isLowSurrogate) + ending
    var kept = 0; var tooMany = stem.length + 1
    while (tooMany - kept > 1) { val middle = (kept + tooMany) / 2; if (fits(cut(middle))) kept = middle else tooMany = middle }
    return if (first.isEmpty()) cut(kept) else first.trimEnd() + "\n" + cut(kept)
}

/** One folder in the Places shelf. [path] is what the server read receives; Home uses the blank default. */
internal enum class FilesPlaceKind { Home, Project, Recent }
internal data class FilesPlace(val label: String, val path: String, val kind: FilesPlaceKind)
internal data class FilesRecent(val path: String, val label: String)

private fun normalizedLocation(path: String): String {
    val trimmed = path.trim().trimEnd('/', '\\').ifEmpty { path.trim().take(1) }
    return if (isWindowsPath(path)) trimmed.replace('\\', '/').lowercase(Locale.ROOT) else trimmed
}

internal fun isWindowsPath(path: String): Boolean =
    path.startsWith("\\\\") || path.firstOrNull()?.isLetter() == true && path.getOrNull(1) == ':'

internal fun sameFileLocation(first: String, second: String): Boolean {
    if (first.isBlank() || second.isBlank()) return first.isBlank() && second.isBlank()
    val a = normalizedLocation(first)
    val b = normalizedLocation(second)
    return if (isWindowsPath(first) || isWindowsPath(second)) a.equals(b, ignoreCase = true) else a == b
}

/** Places: Home, non-archived project folders (primary first), then up to five session recents. */
internal fun filesPlaces(projects: JSONObject?, recents: List<FilesRecent>, homePath: String = ""): List<FilesPlace> {
    val linked = mutableListOf<Pair<String, String>>() // the place's name, path
    projects?.rows("projects").orEmpty().filterNot { it.optBoolean("archived") }.forEach { project ->
        val projectName = project.string("name").ifBlank { project.string("id") }
        val folders = project.rows("folders").filter { it.string("path").isNotBlank() }
        val ordered = folders.sortedByDescending { it.optBoolean("is_primary") }
        ordered.forEach { folder ->
            val path = folder.string("path")
            linked += (if (ordered.size == 1) projectName else joinDots(projectName, folder.string("label").ifBlank { folderLabel(path) })) to path
        }
    }
    val seen = mutableSetOf<String>()
    val projectPlaces = linked.mapNotNull { (label, path) ->
        if (!seen.add(normalizedLocation(path))) return@mapNotNull null
        FilesPlace(label, path, FilesPlaceKind.Project)
    }
    val recentPlaces = recents.mapNotNull { recent ->
        if (recent.path.isBlank()) return@mapNotNull null
        if (homePath.isNotBlank() && sameFileLocation(recent.path, homePath)) return@mapNotNull null
        val location = normalizedLocation(recent.path)
        if (location in seen) return@mapNotNull null
        FilesPlace(recent.label.ifBlank { folderLabel(recent.path) }, recent.path, FilesPlaceKind.Recent)
    }.distinctBy { normalizedLocation(it.path) }.take(5)
    return listOf(FilesPlace("Home", "", FilesPlaceKind.Home)) + projectPlaces + recentPlaces
}

/** Most recent successful folder first, deduped by the server's returned location, capped at five. */
internal fun rememberFilesRecent(recents: List<FilesRecent>, resolvedPath: String): List<FilesRecent> {
    if (resolvedPath.isBlank()) return recents
    val entry = FilesRecent(resolvedPath, folderLabel(resolvedPath))
    return (listOf(entry) + recents.filterNot { sameFileLocation(it.path, resolvedPath) }).take(5)
}

internal enum class FilesOrder { Name, Kind, RecentlyModified, Size }

internal enum class FilesGroupKind {
    All, Folders, Images, Pdfs, Documents, Spreadsheets, Presentations, Archives, Audio, Video, Text, Apps, Other,
    Today, ThisWeek, Earlier, OverTenMib, OneToTenMib, UnderOneMib, Unknown,
}

internal data class FilesSection(val kind: FilesGroupKind, val rows: List<FilesRow>)
internal data class FilesLayout(
    val visibleRows: List<FilesRow>,
    val sections: List<FilesSection>,
    val hiddenCount: Int,
    val defaultMode: FileViewMode,
) {
    val hiddenOnly: Boolean get() = visibleRows.isEmpty() && hiddenCount > 0
}

private val categoryOrder = mapOf(
    FileCategory.Image to FilesGroupKind.Images,
    FileCategory.Pdf to FilesGroupKind.Pdfs,
    FileCategory.Document to FilesGroupKind.Documents,
    FileCategory.Spreadsheet to FilesGroupKind.Spreadsheets,
    FileCategory.Presentation to FilesGroupKind.Presentations,
    FileCategory.Archive to FilesGroupKind.Archives,
    FileCategory.Audio to FilesGroupKind.Audio,
    FileCategory.Video to FilesGroupKind.Video,
    FileCategory.Text to FilesGroupKind.Text,
    FileCategory.App to FilesGroupKind.Apps,
    FileCategory.Other to FilesGroupKind.Other,
)

/** Filter, sort and group once for one listing/locale/order snapshot. */
internal fun filesLayout(
    listing: FilesListing,
    showHidden: Boolean,
    order: FilesOrder,
    locale: Locale,
    nowMillis: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    directoriesOnly: Boolean = false,
): FilesLayout {
    val folders = mutableListOf<FilesRow>()
    val files = mutableListOf<FilesRow>()
    var hiddenCount = 0
    for (row in listing.rows) {
        if (directoriesOnly && !row.folder) continue
        if (row.name.startsWith(".")) {
            hiddenCount++
            if (!showHidden) continue
        }
        if (row.folder) folders.add(row) else files.add(row)
    }
    val collator = Collator.getInstance(locale).apply { strength = Collator.TERTIARY }
    val byName = Comparator<FilesRow> { a, b ->
        collator.compare(a.name, b.name).takeIf { it != 0 } ?: a.key.compareTo(b.key)
    }
    folders.sortWith(byName)
    fun section(kind: FilesGroupKind, rows: List<FilesRow>) = rows.takeIf { it.isNotEmpty() }?.let { FilesSection(kind, it) }
    val sections = when (order) {
        FilesOrder.Name -> listOfNotNull(section(FilesGroupKind.All, folders + files.sortedWith(byName)))
        FilesOrder.Kind -> buildList<FilesSection> {
            section(FilesGroupKind.Folders, folders)?.let(::add)
            val groups = files.groupBy { row -> categoryOrder[receivedFileCategory(row.name)] ?: FilesGroupKind.Other }
            categoryOrder.values.forEach { kind -> section(kind, groups[kind].orEmpty().sortedWith(byName))?.let(::add) }
        }
        FilesOrder.RecentlyModified -> buildList<FilesSection> {
            section(FilesGroupKind.Folders, folders)?.let(::add)
            val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
            val weekStart = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            val groups = files.groupBy { row ->
                val millis = row.modifiedMillis?.takeIf { it > 0 } ?: return@groupBy FilesGroupKind.Unknown
                val day = Instant.ofEpochMilli(millis).atZone(zone).toLocalDate()
                when {
                    day == today -> FilesGroupKind.Today
                    !day.isBefore(weekStart) && !day.isAfter(today) -> FilesGroupKind.ThisWeek
                    else -> FilesGroupKind.Earlier
                }
            }
            val newest = Comparator<FilesRow> { a, b ->
                (b.modifiedMillis ?: 0L).compareTo(a.modifiedMillis ?: 0L).takeIf { it != 0 } ?: byName.compare(a, b)
            }
            listOf(FilesGroupKind.Today, FilesGroupKind.ThisWeek, FilesGroupKind.Earlier, FilesGroupKind.Unknown).forEach { kind ->
                section(kind, groups[kind].orEmpty().sortedWith(if (kind == FilesGroupKind.Unknown) byName else newest))?.let(::add)
            }
        }
        FilesOrder.Size -> buildList<FilesSection> {
            section(FilesGroupKind.Folders, folders)?.let(::add)
            val groups = files.groupBy { row ->
                val size = row.size ?: return@groupBy FilesGroupKind.Unknown
                when {
                    size > 10L * 1024 * 1024 -> FilesGroupKind.OverTenMib
                    size >= 1L * 1024 * 1024 -> FilesGroupKind.OneToTenMib
                    else -> FilesGroupKind.UnderOneMib
                }
            }
            val largest = Comparator<FilesRow> { a, b ->
                (b.size ?: 0L).compareTo(a.size ?: 0L).takeIf { it != 0 } ?: byName.compare(a, b)
            }
            listOf(FilesGroupKind.OverTenMib, FilesGroupKind.OneToTenMib, FilesGroupKind.UnderOneMib, FilesGroupKind.Unknown).forEach { kind ->
                section(kind, groups[kind].orEmpty().sortedWith(if (kind == FilesGroupKind.Unknown) byName else largest))?.let(::add)
            }
        }
    }
    val visible = sections.singleOrNull()?.rows ?: sections.flatMap { it.rows }
    val images = if (order == FilesOrder.Kind) sections.firstOrNull { it.kind == FilesGroupKind.Images }?.rows.orEmpty().size
        else files.count { receivedFileCategory(it.name) == FileCategory.Image }
    val defaultMode = if (images > 1 && images * 2 >= visible.size || folders.size * 2 > visible.size) FileViewMode.Grid else FileViewMode.List
    return FilesLayout(visible, sections, hiddenCount, defaultMode)
}

/** One confirmed visit. Pending destinations live outside the stack until their answer confirms. */
internal data class FileVisit(
    val id: Long,
    val requestedPath: String,
    val explicitHome: Boolean,
    val autoSelected: Boolean = false,
    val resolvedPath: String = "",
    val parentPath: String? = null,
    val root: String = "",
    val canChangePath: Boolean = false,
    val chosenRowKey: String? = null,
    val parentVisitId: Long? = null,
    val presentation: FileViewMode? = null,
    val scrollIndex: Int = 0,
    val scrollOffset: Int = 0,
    val knownCount: Int? = null,
)

internal data class FilePending(
    val id: Long,
    val parentVisitId: Long,
    val requestedPath: String,
    val explicitHome: Boolean,
    val chosenRowKey: String?,
    val tickOnCommit: Boolean = true,
)

internal data class FilesExplorerState(
    val host: FilesExplorerHost,
    val profileKey: String,
    val stack: List<FileVisit> = emptyList(),
    val pending: FilePending? = null,
    val order: FilesOrder = FilesOrder.Name,
    val showHidden: Boolean = false,
    val nextId: Long = 1,
    val notice: FilesNotice? = null,
    val noticePath: String? = null,
) {
    val current: FileVisit? get() = stack.lastOrNull()
    val activeId: Long? get() = pending?.id ?: current?.id
    val activeRequest: String get() = pending?.requestedPath ?: current?.requestedPath.orEmpty()
    val canPop: Boolean get() = pending == null && stack.size > 1

    /** Start one visit for this host/profile. The first auto-selected display can still be corrected once projects load. */
    fun ensureInitial(requestedPath: String, explicitHome: Boolean = false): FilesExplorerState {
        if (stack.isNotEmpty() || pending != null) return this
        return copy(stack = listOf(FileVisit(id = nextId, requestedPath = requestedPath, explicitHome = explicitHome,
            autoSelected = requestedPath.isBlank() && !explicitHome)), nextId = nextId + 1)
    }

    fun updateInitial(requestedPath: String): FilesExplorerState {
        if (requestedPath.isBlank()) return this
        val first = stack.singleOrNull() ?: return this
        if (pending != null || !first.autoSelected || first.requestedPath == requestedPath) return this
        return copy(stack = listOf(first.copy(
            requestedPath = requestedPath, autoSelected = false, resolvedPath = "", parentPath = null, root = "",
            canChangePath = false, chosenRowKey = null, parentVisitId = null, presentation = null,
            scrollIndex = 0, scrollOffset = 0, knownCount = null,
        )))
    }

    fun resetTo(requestedPath: String, explicitHome: Boolean = false): FilesExplorerState =
        copy(stack = listOf(FileVisit(id = nextId, requestedPath = requestedPath, explicitHome = explicitHome)), pending = null, nextId = nextId + 1,
            notice = null, noticePath = null)

    fun sameDestination(requestedPath: String, explicitHome: Boolean): Boolean {
        val shown = current ?: return false
        if (pending != null) return pending.requestedPath == requestedPath && pending.explicitHome == explicitHome
        if (shown.explicitHome != explicitHome) return false
        if (requestedPath.isBlank() && shown.requestedPath.isBlank()) return true
        return requestedPath.isNotBlank() && (sameFileLocation(requestedPath, shown.requestedPath) || sameFileLocation(requestedPath, shown.resolvedPath))
    }

    /** Create a pending destination; the stack is untouched until [confirmListing] accepts the matching answer. */
    fun beginNavigation(requestedPath: String, explicitHome: Boolean = false, chosenRowKey: String? = null): FilesExplorerState {
        val shown = current
        if (pending == null && shown != null && requestedPath.isBlank() && explicitHome && shown.requestedPath.isBlank()) {
            if (shown.explicitHome && !shown.autoSelected && notice == null && noticePath == null) return this
            return copy(stack = stack.dropLast(1) + shown.copy(explicitHome = true, autoSelected = false), notice = null, noticePath = null)
        }
        if (pending == null && sameDestination(requestedPath, explicitHome)) return this
        val parent = shown ?: return ensureInitial(requestedPath)
        val settled = if (parent.autoSelected) stack.dropLast(1) + parent.copy(autoSelected = false) else stack
        val destination = FilePending(nextId, parent.id, requestedPath, explicitHome, chosenRowKey)
        return copy(stack = settled, pending = destination, nextId = nextId + 1, notice = null, noticePath = null)
    }

    fun cancelPending(): FilesExplorerState = if (pending == null) this else copy(pending = null)

    /** A retry keeps the same request but is not a second enter, so it must not tick again. */
    fun retryPending(): FilesExplorerState = pending?.takeIf { it.tickOnCommit }?.let { copy(pending = it.copy(tickOnCommit = false)) } ?: this

    /** Commit exactly the request id that produced [listing]. Refreshes update the current visit in place. */
    fun confirmListing(requestId: Long, listing: FilesListing): FilesExplorerState {
        val pending = pending
        if (pending != null && pending.id == requestId && listing.requestedPath == pending.requestedPath) {
            val visit = FileVisit(
                id = pending.id,
                requestedPath = pending.requestedPath,
                explicitHome = pending.explicitHome,
                resolvedPath = listing.resolvedPath,
                parentPath = listing.parentPath,
                root = listing.root,
                canChangePath = listing.canChangePath,
                chosenRowKey = pending.chosenRowKey,
                parentVisitId = pending.parentVisitId,
                knownCount = listing.knownCount.takeIf { !listing.stale },
            )
            return copy(stack = stack + visit, pending = null)
        }
        val current = current
        if (pending == null && current != null && current.id == requestId && listing.requestedPath == current.requestedPath) {
            val resolvedNotice = !listing.stale && noticePath == listing.requestedPath
            return copy(stack = stack.dropLast(1) + current.copy(
                resolvedPath = listing.resolvedPath,
                parentPath = listing.parentPath,
                root = listing.root,
                canChangePath = listing.canChangePath,
                knownCount = listing.knownCount.takeIf { !listing.stale },
            ), notice = if (resolvedNotice) null else notice, noticePath = if (resolvedNotice) null else noticePath)
        }
        return this
    }

    fun setPresentation(mode: FileViewMode?): FilesExplorerState {
        val visit = current ?: return this
        return copy(stack = stack.dropLast(1) + visit.copy(presentation = mode))
    }

    /** Save an outgoing page's anchor by visit id so a scene disposal cannot overwrite a newer visit's anchor. */
    fun setScrollFor(visitId: Long, index: Int, offset: Int): FilesExplorerState {
        val at = stack.indexOfFirst { it.id == visitId }
        if (at < 0) return this
        val visit = stack[at]
        val nextIndex = index.coerceAtLeast(0)
        val nextOffset = offset.coerceAtLeast(0)
        if (visit.scrollIndex == nextIndex && visit.scrollOffset == nextOffset) return this
        return copy(stack = stack.toMutableList().also { it[at] = visit.copy(scrollIndex = nextIndex, scrollOffset = nextOffset) })
    }

    fun setShowHidden(show: Boolean): FilesExplorerState = if (showHidden == show) this else copy(showHidden = show)
    fun setOrder(next: FilesOrder): FilesExplorerState = if (order == next) this else copy(order = next)

    /** Pop one confirmed folder, leaving the earlier anchor intact. */
    fun pop(): FilesExplorerState {
        if (pending != null) return cancelPending()
        if (stack.size <= 1) return this
        val parent = stack[stack.lastIndex - 1]
        return copy(stack = stack.dropLast(2) + parent, notice = null, noticePath = null)
    }

    /** Return to a visited location without inventing ancestry from the path. */
    fun jumpToVisited(path: String, explicitHome: Boolean = false): FilesExplorerState? {
        val index = stack.indexOfLast { visit ->
            if (explicitHome) visit.explicitHome
            else if (path.isBlank()) visit.explicitHome || visit.requestedPath.isBlank() || sameFileLocation(visit.resolvedPath, path)
            else sameFileLocation(visit.resolvedPath, path) || sameFileLocation(visit.requestedPath, path)
        }
        if (index < 0) return null
        if (index == stack.lastIndex && pending == null) return this
        return copy(stack = stack.take(index + 1), pending = null,
            notice = null, noticePath = null)
    }

    fun clearNotice(): FilesExplorerState = if (notice == null && noticePath == null) this else copy(notice = null, noticePath = null)

    /** A failed enter keeps the parent folder; a missing folder says whether Hermes' Path not found lets it fall back to that parent. */
    fun failedPending(status: Int?, folderGone: Boolean = false): FilesExplorerState {
        val destination = pending ?: return this
        val next = when (status) {
            400 -> FilesNotice.NotAFolder
            403 -> FilesNotice.Forbidden
            404 -> if (folderGone) FilesNotice.MissingShown else FilesNotice.MissingAtRoot
            else -> return this
        }
        return cancelPending().copy(notice = next, noticePath = destination.requestedPath)
    }

    /** A failed confirmed folder walks to its nearest ancestor once; its saved path must be forgotten by the caller. */
    fun failedCurrent(status: Int?, folderGone: Boolean = false): FilesExplorerState {
        if (pending != null) return this
        val shown = current ?: return this
        val failedPath = shown.requestedPath
        return when (status) {
            404 -> {
                if (!folderGone) return copy(notice = FilesNotice.MissingAtRoot, noticePath = failedPath)
                // Home is the final fallback even when its request answered with the server's default folder path.
                val anchor = if (shown.requestedPath.isBlank()) "" else shown.resolvedPath.ifBlank { shown.requestedPath }
                val next = pcFolderFallback(anchor)
                if (next == null) return copy(notice = FilesNotice.MissingAtRoot, noticePath = failedPath)
                val previous = stack.getOrNull(stack.lastIndex - 1)
                val previousPath = previous?.let { it.resolvedPath.ifBlank { it.requestedPath } }.orEmpty()
                val landsOnPrevious = previous?.let { prev ->
                    if (next.isBlank()) prev.explicitHome || previousPath.isBlank()
                    else sameFileLocation(next, previousPath) || sameFileLocation(next, prev.requestedPath)
                } == true
                if (landsOnPrevious) {
                    val parent = previous!!
                    copy(stack = stack.dropLast(2) + parent, notice = FilesNotice.MissingShown, noticePath = failedPath)
                } else {
                    copy(
                        stack = stack.dropLast(1) + FileVisit(id = nextId, requestedPath = next, explicitHome = next.isBlank()),
                        pending = null, nextId = nextId + 1, notice = FilesNotice.MissingShown, noticePath = failedPath,
                    )
                }
            }
            403 -> copy(notice = FilesNotice.Forbidden, noticePath = failedPath)
            400 -> copy(notice = FilesNotice.NotAFolder, noticePath = failedPath)
            else -> this
        }
    }

}

/** What a local fallback or failed enter tells the owner, kept as a value so copy stays in the UI. */
internal enum class FilesNotice { MissingShown, MissingAtRoot, Forbidden, NotAFolder }

/** Error states need different copy and actions; 403/401/400/404 never offer a futile Retry. */
internal enum class FilesErrorKind { Offline, Missing, NotAFolder, Denied, TooLarge, Other }
internal fun filesErrorKind(offline: Boolean, status: Int?): FilesErrorKind = when {
    offline -> FilesErrorKind.Offline
    status == 403 || status == 401 -> FilesErrorKind.Denied
    status == 400 -> FilesErrorKind.NotAFolder
    status == 404 || status == 410 -> FilesErrorKind.Missing
    status == 413 -> FilesErrorKind.TooLarge
    else -> FilesErrorKind.Other
}
