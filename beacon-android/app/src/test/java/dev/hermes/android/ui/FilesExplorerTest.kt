package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale

/** Row 477 P1: the folder/visit model is pure JVM code and owns the settled navigation rules. */
class FilesExplorerTest {
    private fun file(name: String, path: String = "/root/$name", size: Long? = null, modified: Any? = null, folder: Boolean = false, broken: Boolean = false) =
        JSONObject().put("name", name).put("path", path).put("is_directory", folder).put("broken_link", broken).apply {
            if (size == null) put("size", JSONObject.NULL) else put("size", size)
            if (modified != null) put("mtime", modified)
        }

    private fun listing(
        path: String = "/root",
        entries: List<JSONObject>,
        request: String = path,
        root: String? = null,
        parent: String? = "/home",
        canChange: Boolean = true,
        lockedRoot: String? = null,
        rawEntries: JSONArray? = null,
    ): FilesListing? {
        val answer = JSONObject().put("path", path).put("entries", rawEntries ?: JSONArray(entries)).put("can_change_path", canChange)
        if (parent != null) answer.put("parent", parent)
        if (root != null) answer.put("root", root)
        if (lockedRoot != null) answer.put("locked_root", lockedRoot)
        answer.put("_requested_path", request)
        return parseFileListing(answer, request)
    }

    @Test fun listingValidationDistinguishesEmptyUnknownMalformedAliasesBrokenRowsAndFractions() {
        assertNull(parseFileListing(null, "/root"))
        assertNull(parseFileListing(json("path" to "/root"), "/root"))
        assertNull(parseFileListing(json("entries" to JSONArray()), "/root"))
        assertNull(parseFileListing(json("path" to "/root", "entries" to JSONArray(), "_requested_path" to "/elsewhere"), "/root"))

        val parsed = listing(
            path = "/root", entries = listOf(
                file("Docs", "/root/target", folder = true),
                file("My Docs", "/root/target", folder = true),
                file(".cache", "/root/.cache", folder = true),
                file("linked", "/root/linked", broken = true),
                file("draft.md", "/root/draft.md", size = null, modified = 1_797_840_000.5),
            ), lockedRoot = "/root", parent = "/home", root = "/ignored",
        )!!
        assertEquals("/root", parsed.resolvedPath)
        assertEquals("/root", parsed.root)
        assertEquals("/home", parsed.parentPath)
        assertEquals(5, parsed.returnedCount)
        assertEquals(5, parsed.knownCount)
        assertTrue(parsed.complete)
        val docs = parsed.rows.filter { it.path == "/root/target" }
        assertEquals(2, docs.size)
        assertFalse(docs[0].key == docs[1].key)
        assertFalse(parsed.rows.single { it.name == "linked" }.available)
        assertTrue(parsed.rows.single { it.name == "linked" }.brokenLink)
        assertNull(parsed.rows.single { it.name == "draft.md" }.size)
        assertEquals(1_797_840_000_500L, parsed.rows.single { it.name == "draft.md" }.modifiedMillis)

        val malformed = listing(entries = emptyList(), rawEntries = JSONArray().put("not an object").put(file("ok", "/root/ok")))!!
        assertEquals(2, malformed.returnedCount)
        assertNull(malformed.knownCount)
        assertFalse(malformed.complete)

        val duplicated = listing(entries = listOf(file("same.txt", "/root/a/same.txt"), file("same.txt", "/root/a/same.txt")))!!
        assertEquals(1, duplicated.rows.size)
        assertEquals(2, duplicated.knownCount)
    }

    @Test fun emptyFolderHasZeroWhileAnIncompleteListingHasNoCount() {
        val empty = listing(entries = emptyList())!!
        assertEquals(0, empty.knownCount)
        assertTrue(empty.rows.isEmpty())
        val malformed = listing(entries = emptyList(), rawEntries = JSONArray().put(JSONObject().put("path", "/root/no-name")))!!
        assertNull(malformed.knownCount)
        var state = FilesExplorerState(FilesExplorerHost.Files, "profile").ensureInitial("/root")
        state = state.confirmListing(state.current!!.id, empty)
        assertEquals(0, state.current!!.knownCount)
        val malformedChild = listing(path = "/root/child", entries = emptyList(), rawEntries = JSONArray().put(JSONObject().put("path", "/root/child/no-name")))!!
        state = state.beginNavigation("/root/child")
        state = state.confirmListing(state.pending!!.id, malformedChild)
        assertEquals("/root/child", state.current!!.resolvedPath)
        assertNull(state.current!!.knownCount)
    }

    @Test fun aNameIsNeverBrokenInsideAWordAndKeepsItsEnding() {
        fun lines(name: String, room: Int = 12) = fileNameLines(name) { it.length <= room }
        assertEquals("brief.md", lines("brief.md"))
        assertEquals("onboarding.\ncsv", lines("onboarding.csv"))
        assertEquals("synthetic-\nworkspace", lines("synthetic-workspace"))
        assertEquals("a second line too long is cut in its middle", "quarterly-\nrepo…ars.csv", lines("quarterly-reportsofallyears.csv"))
        assertEquals("no ending", "aaaaaa…aaaaa", lines("a".repeat(60)))
        assertEquals("aaaa…aaa.csv", lines("a".repeat(60) + ".csv"))
        assertEquals("تقرير الربع\nالأول.csv", lines("تقرير الربع الأول.csv"))
        assertEquals("a hidden file's dot is no line of its own", ".gitig…utes2", lines(".gitignoreattributes2"))
        assertEquals("half a picture letter is never left", "\uD83D\uDCF7…\uD83D\uDCF7.jpg", lines("\uD83D\uDCF7".repeat(20) + ".jpg", 10))
    }

    @Test fun thumbnailTrimReadsTimesOnceKeepsTiesInOrderAndIgnoresTemporaryFiles() {
        var times = 0
        val removed = mutableListOf<String>()
        fun entry(name: String, time: Long, bytes: Long = 1L) = object : File(name) {
            override fun isFile() = true
            override fun lastModified(): Long { times++; return time }
            override fun length() = bytes
            override fun delete() = removed.add(name)
        }
        fun trim(files: List<File>) = trimFileThumbnails(object : File("thumbnails") {
            override fun listFiles() = files.toTypedArray()
        })
        trim(List(401) { entry("$it", 7) } + entry("active.tmp", 8))
        assertEquals(401, times)
        assertEquals(listOf("400"), removed)
        trim(listOf(entry("older", 1), entry("newer", 2, 64L shl 20)))
        assertEquals(403, times)
        assertEquals(listOf("400", "older"), removed)
    }

    @Test fun placesKeepHomeProjectOrderPrimariesDuplicateProjectNamesAndFiveDistinctRecents() {
        val projects = json("projects" to JSONArray()
            .put(json("id" to "old", "name" to "Old", "archived" to true, "folders" to JSONArray().put(json("path" to "/old"))))
            .put(json("id" to "a", "name" to "Alpha", "archived" to false, "folders" to JSONArray()
                .put(json("path" to "/a/second", "label" to "Shared"))
                .put(json("path" to "/a/main", "label" to "Main", "is_primary" to true))))
            .put(json("id" to "b", "name" to "Beta", "archived" to false, "folders" to JSONArray().put(json("path" to "/b/shared", "label" to "Shared"))))
        )
        val recent = listOf(FilesRecent("/a/main", "Main"), FilesRecent("/r/one", "one"), FilesRecent("/r/two", "two"), FilesRecent("/r/three", "three"), FilesRecent("/r/four", "four"), FilesRecent("/r/five", "five"), FilesRecent("/r/six", "six"))
        val places = filesPlaces(projects, recent)
        assertEquals("Home", places.first().label)
        assertEquals("", places.first().path)
        assertEquals(listOf("Alpha · Main", "Alpha · Shared", "Beta"), places.filter { it.kind == FilesPlaceKind.Project }.map { it.label })
        assertEquals(listOf("/a/main", "/a/second", "/b/shared"), places.filter { it.kind == FilesPlaceKind.Project }.map { it.path })
        assertEquals(listOf("/r/one", "/r/two", "/r/three", "/r/four", "/r/five"), places.filter { it.kind == FilesPlaceKind.Recent }.map { it.path })
        val withoutHome = filesPlaces(projects, recent, homePath = "/r/one")
        assertEquals(listOf("/r/two", "/r/three", "/r/four", "/r/five", "/r/six"), withoutHome.filter { it.kind == FilesPlaceKind.Recent }.map { it.path })

        var recents = emptyList<FilesRecent>()
        listOf("/r/one", "/r/two", "/r/three", "/r/four", "/r/five", "/r/six", "/r/three").forEach { recents = rememberFilesRecent(recents, it) }
        assertEquals(listOf("/r/three", "/r/six", "/r/five", "/r/four", "/r/two"), recents.map { it.path })
    }

    @Test fun nameSortKeepsFoldersFirstAndBreaksTiesByLocalizedNameThenExactKey() {
        val parsed = listing(entries = listOf(
            file("zeta.txt", "/root/zeta.txt", size = 4),
            file("same.txt", "/root/a/same.txt", size = 4),
            file("same.txt", "/root/b/same.txt", size = 4),
            file("Shared", "/root/shared", folder = true),
            file("Another", "/root/another", folder = true),
        ))!!
        val layout = filesLayout(parsed, showHidden = true, order = FilesOrder.Name, locale = Locale.ENGLISH, nowMillis = 0L, zone = ZoneOffset.UTC)
        assertEquals(listOf("Another", "Shared", "same.txt", "same.txt", "zeta.txt"), layout.visibleRows.map { it.name })
        assertEquals("/root/a/same.txt", layout.visibleRows[2].path)
        assertEquals("/root/b/same.txt", layout.visibleRows[3].path)
        assertEquals(FilesGroupKind.All, layout.sections.single().kind)
    }

    @Test fun kindRecentAndSizeGroupWithFoldersAlphabeticalAndUnknownLast() {
        val now = 1_798_012_800_000L // 2026-12-23 08:00 UTC, Wednesday
        val parsed = listing(entries = listOf(
            file("b-folder", "/root/b-folder", folder = true),
            file("a-folder", "/root/a-folder", folder = true),
            file("photo.png", "/root/photo.png", size = 20L * 1024 * 1024, modified = 1_798_012_800_000L),
            file("brief.pdf", "/root/brief.pdf", size = 2L * 1024 * 1024, modified = 1_797_840_000_000L),
            file("old.txt", "/root/old.txt", size = 100, modified = 1_796_112_000_000L),
            file("unknown.bin", "/root/unknown.bin", size = null, modified = null),
        ))!!
        val kind = filesLayout(parsed, true, FilesOrder.Kind, Locale.ENGLISH, now, ZoneOffset.UTC)
        assertEquals(listOf(FilesGroupKind.Folders, FilesGroupKind.Images, FilesGroupKind.Pdfs, FilesGroupKind.Text, FilesGroupKind.Other), kind.sections.map { it.kind })
        assertEquals(listOf("a-folder", "b-folder"), kind.sections.first().rows.map { it.name })

        val recent = filesLayout(parsed, true, FilesOrder.RecentlyModified, Locale.ENGLISH, now, ZoneOffset.UTC)
        assertEquals(listOf(FilesGroupKind.Folders, FilesGroupKind.Today, FilesGroupKind.ThisWeek, FilesGroupKind.Earlier, FilesGroupKind.Unknown), recent.sections.map { it.kind })
        assertEquals("photo.png", recent.sections.first { it.kind == FilesGroupKind.Today }.rows.single().name)
        assertEquals("brief.pdf", recent.sections.first { it.kind == FilesGroupKind.ThisWeek }.rows.single().name)

        val size = filesLayout(parsed, true, FilesOrder.Size, Locale.ENGLISH, now, ZoneOffset.UTC)
        assertEquals(listOf(FilesGroupKind.Folders, FilesGroupKind.OverTenMib, FilesGroupKind.OneToTenMib, FilesGroupKind.UnderOneMib, FilesGroupKind.Unknown), size.sections.map { it.kind })
        assertEquals("photo.png", size.sections.first { it.kind == FilesGroupKind.OverTenMib }.rows.single().name)
        assertEquals("brief.pdf", size.sections.first { it.kind == FilesGroupKind.OneToTenMib }.rows.single().name)
    }

    @Test fun kindLayoutReadsTheListingOnceAndCountsOnlyEligibleHiddenRows() {
        val original = listing(entries = listOf(file(".hidden.zip"), file("a.jpg"), file("b.png"), file("notes.txt"),
            file(".folder", folder = true), file("folder", folder = true)))!!
        var reads = 0
        val counted = original.copy(rows = object : AbstractList<FilesRow>() {
            override val size = original.rows.size
            override fun get(index: Int) = original.rows[index].also { reads++ }
        })
        val layout = filesLayout(counted, false, FilesOrder.Kind, Locale.ENGLISH, 0L)
        assertEquals(original.rows.size, reads)
        assertEquals(2, layout.hiddenCount)
        assertEquals(FileViewMode.Grid, layout.defaultMode)
        assertEquals(listOf("folder", "a.jpg", "b.png", "notes.txt"), layout.visibleRows.map { it.name })
        val picker = filesLayout(original, true, FilesOrder.Kind, Locale.ENGLISH, 0L, directoriesOnly = true)
        assertEquals(1, picker.hiddenCount)
        assertEquals(setOf("folder", ".folder"), picker.visibleRows.map { it.name }.toSet())
    }

    @Test fun hiddenOnlyAndTheDefaultViewAreDerivedWithoutEnumeratingChildren() {
        val hidden = listing(entries = listOf(file(".cache", "/root/.cache", folder = true)))!!
        val none = filesLayout(hidden, false, FilesOrder.Name, Locale.ENGLISH, 0L, ZoneOffset.UTC)
        assertTrue(none.hiddenOnly)
        assertEquals(0, none.visibleRows.size)
        val images = listing(entries = listOf(file("one.png"), file("two.png"), file("notes.md")))!!
        assertEquals(FileViewMode.Grid, filesLayout(images, true, FilesOrder.Name, Locale.ENGLISH, 0L, ZoneOffset.UTC).defaultMode)
        val oneImage = listing(entries = listOf(file("one.png"), file("notes.md")))!!
        assertEquals(FileViewMode.List, filesLayout(oneImage, true, FilesOrder.Name, Locale.ENGLISH, 0L, ZoneOffset.UTC).defaultMode)
        val folders = listing(entries = listOf(file("a", "/root/a", folder = true), file("b", "/root/b", folder = true), file("notes.md")))!!
        assertEquals(FileViewMode.Grid, filesLayout(folders, true, FilesOrder.Name, Locale.ENGLISH, 0L, ZoneOffset.UTC).defaultMode)
        val half = listing(entries = listOf(file("a", "/root/a", folder = true), file("notes.md")))!!
        assertEquals(FileViewMode.List, filesLayout(half, true, FilesOrder.Name, Locale.ENGLISH, 0L, ZoneOffset.UTC).defaultMode)
        assertEquals(FileViewMode.List, none.defaultMode)
    }

    @Test fun initialAutoSelectionMovesToTheFirstProjectOnceButExplicitHomeAndNavigationStay() {
        var state = FilesExplorerState(FilesExplorerHost.Files, "profile").ensureInitial("")
        val initialId = state.current!!.id
        state = state.confirmListing(initialId, listing(path = "/home/default", request = "", entries = listOf(file("x", "/home/default/x", folder = true)))!!)
        assertEquals("/home/default", state.current!!.resolvedPath)

        state = state.updateInitial("/projects/one")
        assertEquals("/projects/one", state.current!!.requestedPath)
        assertEquals("", state.current!!.resolvedPath)
        assertNull(state.current!!.knownCount)
        assertEquals(initialId, state.current!!.id)
        assertEquals(state, state.updateInitial("/projects/two"))

        val autoHome = FilesExplorerState(FilesExplorerHost.Files, "profile").ensureInitial("")
        val loadedHome = autoHome.confirmListing(autoHome.current!!.id, listing(path = "/home/default", request = "", entries = emptyList())!!)
        val explicitHome = loadedHome.beginNavigation("", explicitHome = true)
        assertNull("Tapping Home while already there must not add a second visit", explicitHome.pending)
        assertEquals(1, explicitHome.stack.size)
        assertTrue(explicitHome.current!!.explicitHome)
        assertFalse(explicitHome.current!!.autoSelected)
        assertEquals("/home/default", explicitHome.current!!.resolvedPath)
        assertEquals(explicitHome, explicitHome.updateInitial("/projects/one"))

        val savedHome = FilesExplorerState(FilesExplorerHost.Files, "profile").ensureInitial("", explicitHome = true)
        assertTrue(savedHome.current!!.explicitHome)
        assertFalse(savedHome.current!!.autoSelected)
        assertEquals(savedHome, savedHome.updateInitial("/projects/one"))

        val home = FilesExplorerState(FilesExplorerHost.Files, "profile").resetTo("", explicitHome = true).updateInitial("/projects/one")
        assertTrue(home.current!!.explicitHome)
        assertEquals("", home.current!!.requestedPath)

        var nested = FilesExplorerState(FilesExplorerHost.Files, "profile").ensureInitial("").updateInitial("/projects/one")
        nested = nested.confirmListing(nested.current!!.id, listing(path = "/projects/one", request = "/projects/one", entries = emptyList())!!)
        nested = nested.beginNavigation("/projects/one/sub")
        assertEquals(nested, nested.updateInitial("/projects/two"))
        nested = nested.confirmListing(nested.pending!!.id, listing(path = "/projects/one/sub", request = "/projects/one/sub", entries = emptyList())!!)
        assertEquals(nested, nested.updateInitial("/projects/two"))
        assertEquals(2, nested.stack.size)
    }

    @Test fun onlyAnAccountWithNoSavedFolderAutoSelectsItsFirstProject() {
        val projects = json("projects" to JSONArray().put(json("id" to "a", "folders" to JSONArray().put(json("path" to "/projects/one", "is_primary" to true)))))
        assertEquals("/projects/one", filesAutoProjectFolder(null, projects))
        assertEquals("Explicit saved Home stays", "", filesAutoProjectFolder("", projects))
        assertEquals("A saved folder is not replaced", "", filesAutoProjectFolder("/saved", projects))
    }

    @Test fun englishFolderCountsUseTheSingularAndPluralForms() {
        assertEquals("1 item", pluralText(EmptyUiStrings, "{n} items", 1, Locale.ENGLISH, category = "one"))
        assertEquals("2 items", pluralText(EmptyUiStrings, "{n} items", 2, Locale.ENGLISH, category = "other"))
    }

    @Test fun visitsCommitOnlyMatchingAnswersAndAThenBThenCBackRestoresTheInitiatingRow() {
        var state = FilesExplorerState(FilesExplorerHost.Files, "profile").ensureInitial("/root")
        val idA = state.current!!.id
        state = state.confirmListing(idA, listing(path = "/root", request = "/root", entries = listOf(file("A", "/root/A", folder = true)))!!)
        assertEquals("/root", state.current!!.resolvedPath)
        assertEquals(1, state.current!!.knownCount)

        state = state.beginNavigation("/root/A", chosenRowKey = "row-a")
        val pendingA = state.pending!!.id
        assertEquals(1, state.stack.size)
        assertTrue(state.confirmListing(pendingA + 99, listing(path = "/root/A", request = "/root/A", entries = emptyList())!!).pending != null)
        state = state.confirmListing(pendingA, listing(path = "/root/A", request = "/root/A", parent = "/root", entries = listOf(file("B", "/root/A/B", folder = true)))!!)
        assertEquals(listOf("/root", "/root/A"), state.stack.map { it.resolvedPath })
        assertEquals("row-a", state.current!!.chosenRowKey)
        assertEquals(1, state.current!!.knownCount)

        state = state.beginNavigation("/root/A/B", chosenRowKey = "row-b")
        state = state.confirmListing(state.pending!!.id, listing(path = "/root/A/B", request = "/root/A/B", parent = "/root/A", entries = listOf(file("C", "/root/A/B/C", folder = true)))!!)
        state = state.beginNavigation("/root/A/B/C", chosenRowKey = "row-c")
        state = state.confirmListing(state.pending!!.id, listing(path = "/root/A/B/C", request = "/root/A/B/C", parent = "/root/A/B", entries = emptyList())!!)
        assertEquals(listOf("/root", "/root/A", "/root/A/B", "/root/A/B/C"), state.stack.map { it.resolvedPath })
        assertEquals(0, state.current!!.knownCount)

        state = state.pop()
        assertEquals("/root/A/B", state.current!!.resolvedPath)
        state = state.pop().pop()
        assertEquals("/root", state.current!!.resolvedPath)
        state = state.pop()
        assertEquals(1, state.stack.size)
        assertEquals("/root", state.current!!.resolvedPath)
    }

    @Test fun sameLocationTapsCancelPendingAndVisitedJumpsDoNotInventParents() {
        var state = FilesExplorerState(FilesExplorerHost.Files, "profile").ensureInitial("/root")
        state = state.confirmListing(state.current!!.id, listing(entries = emptyList())!!)
        assertEquals(state, state.beginNavigation("/root", explicitHome = false))
        assertTrue(state.sameDestination("/root/", explicitHome = false))
        assertFalse(state.sameDestination("", explicitHome = true))

        state = state.beginNavigation("/root/child", chosenRowKey = "child-key")
        assertEquals("/root/child", state.pending!!.requestedPath)
        assertEquals("child-key", state.pending!!.chosenRowKey)
        state = state.cancelPending()
        assertNull(state.pending)
        assertEquals(1, state.stack.size)

        state = state.beginNavigation("/root/child", chosenRowKey = "child-key")
        state = state.confirmListing(state.pending!!.id, listing(path = "/root/child", request = "/root/child", parent = "/root", entries = emptyList())!!)
        state = state.beginNavigation("/root/child/deep", chosenRowKey = "deep-key")
        state = state.confirmListing(state.pending!!.id, listing(path = "/root/child/deep", request = "/root/child/deep", parent = "/root/child", entries = emptyList())!!)
        assertNull(state.jumpToVisited("/root/never-visited"))
        val jumped = state.jumpToVisited("/root/child")!!
        assertEquals(listOf("/root", "/root/child"), jumped.stack.map { it.resolvedPath })
    }

    @Test fun viewScrollAndHomeModeStayPerVisitAcrossResizeAndProfileReset() {
        var state = FilesExplorerState(FilesExplorerHost.Files, "profile-a").ensureInitial("/root/project")
        state = state.confirmListing(state.current!!.id, listing(path = "/root/project", request = "/root/project", entries = emptyList())!!)
        state = state.setPresentation(FileViewMode.Grid).setScrollFor(state.current!!.id, 12, 34)
        assertEquals(FileViewMode.Grid, state.current!!.presentation)
        assertEquals(12, state.current!!.scrollIndex)
        assertEquals(34, state.current!!.scrollOffset)
        val home = state.beginNavigation("", explicitHome = true)
        assertTrue(home.pending!!.explicitHome)
        val homeVisit = home.confirmListing(home.pending!!.id, listing(path = "/home/default", request = "", entries = emptyList())!!)
        assertTrue(homeVisit.current!!.explicitHome)
        homeVisit.jumpToVisited("")!!.let { back -> assertTrue(back.current!!.explicitHome) }

        val reset = FilesExplorerState(FilesExplorerHost.Files, "profile-b").ensureInitial("/other")
        assertTrue(reset.stack.size == 1)
        assertEquals("profile-b", reset.profileKey)
        assertEquals("/other", reset.current!!.requestedPath)
    }

    @Test fun scaleFixturesOfOneHundredOneThousandAndFiveThousandRemainStable() {
        listOf(100, 1_000, 5_000).forEach { count ->
            val rows = (0 until count).map { index ->
                file("item-${index.toString().padStart(5, '0')}.txt", "/large/item-$index.txt", size = index.toLong(), modified = 1_798_012_800_000L + index)
            }
            val parsed = listing(path = "/large", entries = rows)!!
            val layout = filesLayout(parsed, true, FilesOrder.Size, Locale.ENGLISH, 1_798_100_000_000L, ZoneOffset.UTC)
            assertEquals(count, layout.visibleRows.size)
            assertEquals(count, layout.sections.sumOf { it.rows.size })
            assertTrue(layout.sections.first().rows.first().size!! >= layout.sections.last().rows.last().size!!)
            assertEquals(layout, filesLayout(parsed, true, FilesOrder.Size, Locale.ENGLISH, 1_798_100_000_000L, ZoneOffset.UTC))
        }
    }

    @Test fun errorKindsKeepDeniedNonRetryableAndLimitExplicit() {
        assertEquals(FilesErrorKind.Offline, filesErrorKind(true, 404))
        assertEquals(FilesErrorKind.Denied, filesErrorKind(false, 403))
        assertEquals(FilesErrorKind.NotAFolder, filesErrorKind(false, 400))
        assertEquals(FilesErrorKind.Missing, filesErrorKind(false, 404))
        assertEquals(FilesErrorKind.TooLarge, filesErrorKind(false, 413))
        assertEquals(FilesErrorKind.Other, filesErrorKind(false, 503))
    }

    @Test fun failedPendingKeepsTheParentAndExplainsEachLocalFailure() {
        var state = FilesExplorerState(FilesExplorerHost.Files, "profile").resetTo("C:/work")
        state = state.confirmListing(state.current!!.id, listing(path = "C:/work", request = "C:/work", entries = emptyList())!!)
        val missing = state.beginNavigation("C:/work/missing").failedPending(404, folderGone = true)
        assertNull(missing.pending)
        assertEquals("C:/work", missing.current!!.requestedPath)
        assertEquals(FilesNotice.MissingShown, missing.notice)
        assertEquals(FilesNotice.MissingAtRoot, state.beginNavigation("C:/work/not-a-folder").failedPending(404).notice)
        assertEquals(FilesNotice.Forbidden, state.beginNavigation("C:/work/private").failedPending(403).notice)
        assertEquals(FilesNotice.NotAFolder, state.beginNavigation("C:/work/file.txt").failedPending(400).notice)
        val unchanged = state.beginNavigation("C:/work/private").failedPending(500)
        assertNotNull(unchanged.pending)
        assertEquals("C:/work/private", unchanged.pending!!.requestedPath)
    }

    @Test fun failedCurrentWalksAncestorsOnceAndStopsAtMissingHome() {
        var state = FilesExplorerState(FilesExplorerHost.Files, "profile").resetTo("C:/work/docs/taxes")
        state = state.confirmListing(state.current!!.id, listing(path = "C:/work/docs/taxes", request = "C:/work/docs/taxes", entries = emptyList())!!)
        val failed = state.failedCurrent(404, folderGone = true)
        assertEquals("C:/work/docs", failed.current!!.requestedPath)
        assertEquals(FilesNotice.MissingShown, failed.notice)
        assertEquals(1, failed.stack.size)
        val work = failed.failedCurrent(404, folderGone = true)
        assertEquals("C:/work", work.current!!.requestedPath)
        val drive = work.failedCurrent(404, folderGone = true)
        assertEquals("C:/", drive.current!!.requestedPath)
        val home = drive.failedCurrent(404, folderGone = true)
        assertEquals("", home.current!!.requestedPath)
        assertTrue(home.current!!.explicitHome)
        assertEquals(FilesNotice.MissingShown, home.notice)
        val stopped = home.failedCurrent(404, folderGone = true)
        assertEquals("", stopped.current!!.requestedPath)
        assertEquals(FilesNotice.MissingAtRoot, stopped.notice)
        val loadedHome = home.confirmListing(home.current!!.id, listing(path = "C:/home/default", request = "", entries = emptyList())!!)
        val homeGone = loadedHome.failedCurrent(404, folderGone = true)
        assertEquals("Home stays the final fallback", "", homeGone.current!!.requestedPath)
        assertEquals(FilesNotice.MissingAtRoot, homeGone.notice)
        assertEquals("C:/work", work.failedCurrent(404).current!!.requestedPath)
        assertEquals(FilesNotice.MissingAtRoot, work.failedCurrent(404).notice)
        assertEquals(FilesNotice.Forbidden, work.failedCurrent(403).notice)
        assertEquals(FilesNotice.NotAFolder, work.failedCurrent(400).notice)

        var nested = FilesExplorerState(FilesExplorerHost.Files, "profile").resetTo("C:/work")
        nested = nested.confirmListing(nested.current!!.id, listing(path = "C:/work", request = "C:/work", entries = emptyList())!!)
        nested = nested.beginNavigation("C:/work/child", chosenRowKey = "child-row")
        nested = nested.confirmListing(nested.pending!!.id, listing(path = "C:/work/child", request = "C:/work/child", entries = emptyList())!!)
        val backToParent = nested.failedCurrent(404, folderGone = true)
        assertEquals("C:/work", backToParent.current!!.requestedPath)
        assertEquals(FilesNotice.MissingShown, backToParent.notice)
    }

    @Test fun aMissingFolderTappedFromHomeLeavesNoDuplicateHomeOnTheBackStack() {
        var state = FilesExplorerState(FilesExplorerHost.Files, "profile").ensureInitial("")
        state = state.confirmListing(state.current!!.id, listing(path = "C:/synthetic-workspace", request = "", entries = emptyList())!!)
        state = state.beginNavigation("C:/synthetic-workspace/missing", chosenRowKey = "row").failedPending(404, folderGone = true)
        assertEquals(1, state.stack.size)
        assertEquals("", state.current!!.requestedPath)
        assertFalse(state.canPop)
        assertEquals(FilesNotice.MissingShown, state.notice)
        state = state.confirmListing(state.current!!.id, listing(path = "C:/synthetic-workspace", request = "", entries = emptyList())!!)
        assertEquals("The fallback notice belongs to the missing folder", FilesNotice.MissingShown, state.notice)
    }

    @Test fun aNoticeClearsOnlyWhenTheFolderThatRaisedItLoadsFresh() {
        var state = FilesExplorerState(FilesExplorerHost.Files, "profile").resetTo("C:/work")
        state = state.confirmListing(state.current!!.id, listing(path = "C:/work", request = "C:/work", entries = emptyList())!!)
        state = state.failedCurrent(403)
        assertEquals(FilesNotice.Forbidden, state.notice)
        val cached = listing(path = "C:/work", request = "C:/work", entries = emptyList())!!.copy(stale = true)
        assertEquals("A saved copy does not hide the failure", FilesNotice.Forbidden, state.confirmListing(state.current!!.id, cached).notice)
        val fresh = listing(path = "C:/work", request = "C:/work", entries = emptyList())!!
        val loaded = state.confirmListing(state.current!!.id, fresh)
        assertNull(loaded.notice)
        assertNull(loaded.noticePath)
    }

    @Test fun everyNewFilesStringHasAllSixteenCatalogsAndMatchingPlaceholders() {
        val app = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        val catalog = JSONObject(File(app, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
        val keys = listOf(
            "1-10 mb", "actions for {name}", "apps", "archives", "audio", "documents",
            "folders", "go to path", "kind", "over 10 mb", "pdfs", "places", "presentations", "recent folders",
            "recently modified", "showing a saved copy{date}", "size", "spreadsheets", "still opening...", "text",
            "this folder is too large to show here.", "under 1 mb", "{name}, folder", "{name}, folder, open", "{name}, folder, {items}",
            "{name}, folder, {items}, open", "{name}, {state}", "{name}, {type}, open", "{name}, {type}, {size}, open", "{n} items",
            "that folder is no longer available. showing the nearest folder.", "this folder is no longer available.",
            "you don't have access to this folder.", "that path isn't a folder.", "couldn't load this folder. try again.",
            "this file is too large to open here.",
        )
        val placeholders = Regex("\\{[a-zA-Z][a-zA-Z0-9_]*\\}")
        val languages = catalog.keys().asSequence().toList()
        assertEquals(16, languages.size)
        val pluralCategories = mapOf(
            "en" to listOf("one", "other"), "it" to listOf("one", "other"), "ja" to listOf("other"),
            "ru" to listOf("one", "few", "many", "other"), "es" to listOf("one", "other"), "de" to listOf("one", "other"),
            "zh" to listOf("other"), "zh-Hant" to listOf("other"), "pt" to listOf("one", "other"), "ko" to listOf("other"),
            "fr" to listOf("one", "other"), "cs" to listOf("one", "few", "many", "other"), "tr" to listOf("one", "other"),
            "pl" to listOf("one", "few", "many", "other"), "vi" to listOf("other"), "ar" to listOf("zero", "one", "two", "few", "many", "other"),
        )
        keys.forEach { key ->
            val expected = placeholders.findAll(key).map { it.value }.toSet()
            languages.forEach { language ->
                val value = catalog.getJSONObject(language).optString(key)
                assertTrue("$language is missing $key", value.isNotBlank())
                assertEquals("$language changed placeholders in $key", expected, placeholders.findAll(value).map { it.value }.toSet())
            }
        }
        languages.forEach { language ->
            pluralCategories.getValue(language).forEach { category ->
                val value = catalog.getJSONObject(language).optString("{n} items|$category")
                assertTrue("$language is missing the $category plural", value.isNotBlank() && value.contains("{n}"))
            }
        }
        listOf("over 10 mb", "1-10 mb", "under 1 mb").forEach { key ->
            languages.forEach { language ->
                val value = catalog.getJSONObject(language).optString(key)
                assertFalse("$language still writes binary units in $key: $value", listOf("MiB", "МиБ", "Mio").any(value::contains))
            }
        }
    }
}
