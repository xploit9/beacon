package dev.hermes.android.uiux.modules

import dev.hermes.android.EditorState
import dev.hermes.android.core.Scope
import dev.hermes.android.data.hasPcFolder
import dev.hermes.android.data.matchesPcFolder
import dev.hermes.android.data.pcFolderGone
import dev.hermes.android.ui.FileCrumb
import dev.hermes.android.ui.fileBreadcrumbs
import dev.hermes.android.ui.fileModifiedMillis
import dev.hermes.android.ui.initialFilesFolder
import dev.hermes.android.ui.managedFileTrail
import dev.hermes.android.ui.parseFileListing
import dev.hermes.android.ui.pcFolderFallback
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Files: the folder trail, where it opens and the modified time. Synthetic paths only. */
class ModulesFilesTest {
    @Test fun aWindowsPathBecomesADriveThenOneChipPerFolder() {
        assertEquals(
            listOf(FileCrumb("D:", "D:\\"), FileCrumb("Shared", "D:\\Shared"), FileCrumb("Team", "D:\\Shared\\Team"), FileCrumb("Documents", "D:\\Shared\\Team\\Documents")),
            fileBreadcrumbs("D:\\Shared\\Team\\Documents"),
        )
        assertEquals(listOf(FileCrumb("C:", "C:/"), FileCrumb("synthetic-workspace", "C:/synthetic-workspace"), FileCrumb("research", "C:/synthetic-workspace/research")), fileBreadcrumbs("C:/synthetic-workspace/research/"))
        assertEquals(listOf(FileCrumb("C:", "C:\\")), fileBreadcrumbs("C:\\"))
    }

    @Test fun aPosixPathStartsAtTheRoot() {
        assertEquals(listOf(FileCrumb("/", "/"), FileCrumb("home", "/home"), FileCrumb("someone", "/home/someone"), FileCrumb("notes", "/home/someone/notes")), fileBreadcrumbs("/home/someone/notes"))
        assertEquals(listOf(FileCrumb("/", "/")), fileBreadcrumbs("/"))
    }

    @Test fun aNetworkShareIsOneRootChip() {
        assertEquals(listOf(FileCrumb("server\\share", "\\\\server\\share"), FileCrumb("team", "\\\\server\\share\\team")), fileBreadcrumbs("\\\\server\\share\\team"))
    }

    @Test fun aBackslashInsideAPosixFolderNameStaysInThatFolder() {
        assertEquals(
            listOf(FileCrumb("/", "/"), FileCrumb("sandbox", "/sandbox"), FileCrumb("team\\notes", "/sandbox/team\\notes")),
            fileBreadcrumbs("/sandbox/team\\notes"),
        )
    }

    @Test fun noPathHasNoTrail() {
        assertEquals(emptyList<FileCrumb>(), fileBreadcrumbs(""))
        assertEquals(emptyList<FileCrumb>(), fileBreadcrumbs("   "))
    }

    private fun project(id: String, vararg folders: Pair<String, Boolean>, archived: Boolean = false) = JSONObject().put("id", id).put("archived", archived)
        .put("folders", JSONArray(folders.map { (path, primary) -> JSONObject().put("path", path).put("is_primary", primary) }))

    @Test fun filesOpensWhereTheOwnerLastWasThenInTheFirstProjectsMainFolder() {
        val projects = JSONObject().put("projects", JSONArray().put(project("old", "D:/old" to true, archived = true)).put(project("a", "D:/a/docs" to false, "D:/a" to true)).put(project("b", "D:/b" to true)))
        assertEquals("D:/saved", initialFilesFolder("D:/saved", projects))
        assertEquals("D:/a", initialFilesFolder("", projects))
        assertEquals("D:/b", initialFilesFolder("", JSONObject().put("projects", JSONArray().put(project("none")).put(project("b", "D:/b" to false)))))
        assertEquals("", initialFilesFolder("", null))
        assertEquals("", initialFilesFolder("", JSONObject().put("projects", JSONArray())))
    }

    @Test fun theModifiedTimeComesFromHermesMtimeInSecondsOrMilliseconds() {
        assertEquals(1_761_897_600_000L, fileModifiedMillis(JSONObject().put("mtime", 1_761_897_600)))
        assertEquals(1_761_897_600_000L, fileModifiedMillis(JSONObject().put("mtime", 1_761_897_600_000L)))
        assertEquals(1_761_897_600_500L, fileModifiedMillis(JSONObject().put("mtime", 1_761_897_600.5)))
        assertEquals(0L, fileModifiedMillis(JSONObject().put("name", "notes.md").put("size", 28)))
        assertEquals(0L, fileModifiedMillis(JSONObject().put("mtime", "yesterday")))
    }

    @Test fun aManagedTrailComesFromHermesParentAndStopsAtItsLockedRoot() {
        val path = "C:\\Users\\me\\Documents\\Taxes"
        val listing = JSONObject().put("path", path).put("parent", "C:\\Users\\me\\Documents")
            .put("root", JSONObject.NULL).put("locked_root", JSONObject.NULL).put("entries", JSONArray())
        assertEquals(listOf("C:", "Users", "me", "Documents", "Taxes"), managedFileTrail(requireNotNull(parseFileListing(listing, path))).map { it.label })
        listing.put("locked_root", "C:\\Users\\me")
        assertEquals(listOf("me", "Documents", "Taxes"), managedFileTrail(requireNotNull(parseFileListing(listing, path))).map { it.label })
        val root = JSONObject().put("path", path).put("parent", JSONObject.NULL).put("entries", JSONArray())
        assertEquals(listOf("Taxes"), managedFileTrail(requireNotNull(parseFileListing(root, path))).map { it.label })
    }

    @Test fun aPcFolderMatchesOnlyItsOwnAccountAndRequestedPath() {
        val scope = Scope("https://fixture.invalid", "owner-a", "default", nativeProvider = "provider")
        val listing = JSONObject().put("_scope_key", scope.key).put("_requested_path", "C:/work")
            .put("path", "C:\\work").put("entries", JSONArray())
        assertTrue(listing.hasPcFolder())
        assertTrue(listing.matchesPcFolder(scope, "C:/work"))
        assertFalse(listing.matchesPcFolder(scope, "C:/other"))
        assertFalse(listing.matchesPcFolder(scope.copy(profile = "other"), "C:/work"))
        assertFalse(JSONObject().put("path", "C:/work").put("entries", JSONObject.NULL).hasPcFolder())
    }

    @Test fun aMissingSavedFolderFallsBackToItsNearestAncestorThenHome() {
        assertEquals("C:\\Users\\me\\Documents", pcFolderFallback("C:\\Users\\me\\Documents\\Taxes"))
        assertEquals("C:/", pcFolderFallback("C:/work"))
        assertEquals("", pcFolderFallback("C:\\"))
        assertNull(pcFolderFallback(""))
    }

    @Test fun aMissingFolderWalksUpOnlyWhenHermesSaysPathNotFound() {
        assertTrue(JSONObject().put("_status", 404).put("_detail", "Path not found").pcFolderGone())
        assertFalse("an older Hermes answers 404 for every route", JSONObject().put("_status", 404).put("_detail", "Not Found").pcFolderGone())
        assertFalse("a 404 without the plugin's detail walks nowhere", JSONObject().put("_status", 404).pcFolderGone())
        assertFalse(JSONObject().put("_status", 403).put("_detail", "Path not found").pcFolderGone())
    }

    @Test fun theEditorIsEditableOnlyForAnOpenedEditableTextPreview() {
        assertTrue(EditorState(opened = true).editable)
        assertFalse(EditorState(opened = false).editable)
        assertFalse(EditorState(opened = true, path = "photo.png").editable)
        assertFalse(EditorState(opened = true, metadata = JSONObject().put("binary", true)).editable)
        assertFalse(EditorState(opened = true, metadata = JSONObject().put("truncated", true)).editable)
        assertFalse(EditorState(opened = true, metadata = JSONObject().put("edit_blocked_reason", "Read only")).editable)
        assertFalse(EditorState(opened = true, metadata = JSONObject().put("preview_kind", "office")).editable)
        assertTrue(EditorState(opened = true, metadata = JSONObject().put("preview_kind", "office").put("editable", true)).editable)
    }
}
