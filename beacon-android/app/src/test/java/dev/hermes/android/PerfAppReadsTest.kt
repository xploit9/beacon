package dev.hermes.android

import dev.hermes.android.core.listRowsPaintable
import dev.hermes.android.data.historyFilterRequest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * perf-app (Beacon 1.2.10): the two reads a tap no longer pays for.
 *
 * 1. A list read already on its way serves every caller asking for the same list, so the drawer's tap, a chat event and
 *    the quiet tick arriving together cost one `/api/sessions` per profile instead of one each. A change since it started
 *    is the exception: that read throws its own answer away, so its caller must get the fresh read it was owed.
 * 2. An all-profiles History refresh takes the profile catalogue from the saved screen the start already reads, so the
 *    per-profile list reads no longer wait a whole round trip behind `/api/profiles`. Only a phone with no saved
 *    catalogue asks the server.
 *
 * The rule cases below are behavioural. The two wirings are read from the source, the way PerfGSourceTest pins the
 * paths a device number cannot show on its own.
 */
class PerfAppReadsTest {
    private fun module() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private fun source(path: String) = File(module(), path).readText().replace("\r\n", "\n")
    private val vm by lazy { source("src/main/java/dev/hermes/android/BeaconViewModel.kt") }

    private fun body(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("$from is gone", start >= 0)
        val end = text.indexOf(to, start)
        assertTrue("$to is gone after $from", end > start)
        return text.substring(start, end)
    }

    @Test fun aListReadOnItsWayServesEveryCallerUntilSomethingChanges() {
        // The common case: a read started at the revision that is still current is everybody's answer.
        assertTrue(listReadServes(active = true, startedAtRevision = 7, revision = 7))
        // A change after it started bumps the revision: that read discards itself, so a caller needs a fresh one.
        assertFalse("a read from before a change is not the answer", listReadServes(active = true, startedAtRevision = 6, revision = 7))
        // A finished read serves nobody; the caller's own read is how it gets an answer.
        assertFalse(listReadServes(active = false, startedAtRevision = 7, revision = 7))
        // The very first refresh of a process has no read of its own to join (revision starts at -1).
        assertFalse(listReadServes(active = false, startedAtRevision = -1, revision = 0))
        println("PERF_APP_LIST_READ_RULE_OK")
    }

    @Test fun theListRefreshJoinsAReadOfTheSameListAndRecordsItsRevision() {
        val refresh = body(vm, "fun refreshSessions(", "private fun watchSessions(")
        assertTrue("an in-flight read of the same list is returned",
            refresh.contains("indexFetch?.takeIf { listReadServes(it.isActive, indexFetchRevision, sessionIndexRevision) }?.let { return it }"))
        assertTrue("the join is judged inside the same fetch key",
            refresh.indexOf("if (indexFetchKey == fetchKey)") < refresh.indexOf("listReadServes("))
        assertTrue("the read records the revision it started at", refresh.contains("indexFetchRevision = revision"))
        assertTrue("the join comes before the request counter, so a joined call starts no read",
            refresh.indexOf("listReadServes(") < refresh.indexOf("val request = ++sessionIndexRequest"))
        assertTrue("a joined call is answered by the running job", refresh.contains(".also { indexFetch = it }"))
        // The fence: a read from before a change discards its own answer, so returning it would leave the caller with
        // nothing. No second, revision-blind join may exist beside this one.
        assertFalse("only a read at the current revision is an answer",
            refresh.contains("if (!force || joinActive)"))
        // The quiet tick keeps its own early exit, which is what stops it asking behind the drawer's read.
        val quiet = body(vm, "private suspend fun refreshSessionsQuietly(", "private fun forgetUnarchivedElsewhere(")
        assertTrue("a tick never reads behind the drawer's read", quiet.contains("if (indexFetch?.isActive == true) return"))
    }

    @Test fun anAllProfilesRefreshTakesTheCatalogueTheStartAlreadyRead() {        val refresh = body(vm, "fun refreshSessions(", "private fun watchSessions(")
        val known = refresh.indexOf("_data.value[\"navigation-profiles\"]")
        assertTrue("the saved catalogue is the source", known >= 0)
        val saved = refresh.indexOf("knownProfiles.ifEmpty { c.nativeAuthorizedProfiles() }")
        assertTrue("the server is asked only when nothing is saved", saved > known)
        assertTrue("there is exactly one server catalogue read on this path",
            refresh.split("nativeAuthorizedProfiles()").size - 1 == 1)
        // The profiles it decides go straight into the parallel per-profile read, so no profile waits behind it.
        val reads = refresh.indexOf("readProfileSessions(profileIds, allProfiles, ::current, read = ::readProfile)")
        assertTrue("the ids feed the parallel read", reads > saved)
        assertTrue("every profile still reads at the same time", refresh.contains("Every profile reads at the same time"))
    }

    @Test fun theAllProfilesRefreshTakesTheSingleReadFirstAndFallsBackToTheLoop() {
        val refresh = body(vm, "fun refreshSessions(", "private fun watchSessions(")
        val single = refresh.indexOf("readHistoryAll(c, scope, archived, knownProfiles, hidden, order, ::current)")
        val loop = refresh.indexOf("readProfileSessions(profileIds, allProfiles, ::current, read = ::readProfile)")
        assertTrue("the single read is asked first", single >= 0)
        assertTrue("the loop is still the fallback", loop > single)
        assertTrue("the single read is only used where it can answer", refresh.contains("if (allProfiles && !archived && !threads && query.isBlank())"))
        val read = body(vm, "private suspend fun readHistoryAll(", "fun refreshSessions(")
        assertTrue("a 304 returns the rows its own tag belongs to",
            read.contains("if (answer.first == 304) return cached ?: HistoryAllRead.Unsupported"))
        assertTrue("the tag is never held without its rows",
            vm.contains("private val historyAllCopies = mutableMapOf<String, HistoryAllRead.Rows>()"))
        assertTrue("a cached answer goes through the normal publish", refresh.contains("if (single is HistoryAllRead.Rows)"))
        // The cold-start catalogue read in front of the single read: it is asked before any profile list is computed, and
        // the answer's own profiles are the fallback list, so the read that replaces the catalogue never waits behind it.
        assertTrue("the single read goes before any profile list is computed", single < refresh.indexOf("val profileIds ="))
        assertTrue("the answer's own profiles decide the fallback list",
            refresh.contains("(single as? HistoryAllRead.Rows)?.profiles ?: knownProfiles.ifEmpty { c.nativeAuthorizedProfiles() }"))
        assertTrue("the tag goes back as If-None-Match", read.contains("header(\"If-None-Match\", it)"))
        assertTrue("an answer with no tag is a plain read", read.contains("takeIf(String::isNotBlank)"))
        // A literal needle: the source reads ${scope.key}, so the test must not interpolate it.
        assertTrue("the tag is kept per scope and view", read.contains("\"\${scope.key}|\$archived|\$hidden|\$order\""))
        assertTrue("the raw status is read, so a 304 is an outcome", read.contains("Triple(response.code"))
        assertTrue("a failed read falls back instead of failing the drawer", read.contains("return HistoryAllRead.Unsupported"))
    }

    @Test fun historyPaintsItsSavedCopyInTheTapFrame() {
        // A blank query can paint its own saved rows; a search keeps its separate result list.
        assertTrue("the plain list may be painted", listRowsPaintable("", archived = false, threads = false))
        assertFalse("a search draws its own rows", listRowsPaintable("x", archived = false, threads = false))
        assertTrue("the archived view paints its saved rows", listRowsPaintable("", archived = true, threads = false))
        assertTrue("threads paint their saved rows", listRowsPaintable("", archived = false, threads = true))
        // The saved copy belongs to one account and one profile, and to the exact view that is asked for.
        assertNotEquals("an all-profiles copy is not the single-profile copy",
            historyFilterRequest("", false, false, "", "recent", allProfiles = false),
            historyFilterRequest("", false, false, "", "recent", allProfiles = true))
        val refresh = body(vm, "fun refreshSessions(", "private fun watchSessions(")
        val saved = refresh.indexOf("screens.exact(scope, \"history-filter\", filterRequest)")
        // The guard at the top of the function is also a `return viewModelScope.launch`, so the read's own launch is
        // named by the supervisorScope it opens.
        val scheduled = refresh.indexOf("return viewModelScope.launch {\n          try { supervisorScope {")
        val loading = refresh.indexOf("historyLoading = true, sessions = savedCopy ?: it.sessions")
        assertTrue("the tap reads the saved copy", saved >= 0)
        assertTrue("the read's own launch is still there", scheduled > saved)
        assertTrue("the saved copy and the loading row are one frame", loading > saved)
        assertTrue("it is gated by which view can paint these rows", refresh.contains("takeIf { listRowsPaintable(query, archived, threads) }"))
        println("PERF_APP_CACHE_FIRST_OK")
    }

    @Test fun freshRowsGoOnScreenBeforeTheBookkeeping() {
        val refresh = body(vm, "fun refreshSessions(", "private fun watchSessions(")
        val publish = refresh.indexOf("sessions = if (query.isBlank()) rows else it.sessions")
        val save = refresh.indexOf("screens.put(scope, \"history-filter\", filterRequest, indexReadAt, result, filterVersion)")
        val search = refresh.indexOf("storeData(\"history:search\", result.put(\"query\", query))")
        val deleted = refresh.indexOf("refreshLocalDeletedHistory()")
        val read = refresh.indexOf("readHistoryAll(c, scope, archived, knownProfiles, hidden, order, ::current)")
        assertTrue("the fresh rows are published", publish >= 0)
        assertTrue("the saved copy is written", save >= 0)
        assertTrue("the search store is written", search >= 0)
        assertTrue("the deletion pass runs", deleted >= 0)
        assertTrue("the single read is asked", read >= 0)
        // Nothing that is only bookkeeping may stand between a correct list and the frame that draws it.
        assertTrue("the saved copy is written after the publish", save > publish)
        assertTrue("the search store is written after the publish", search > publish)
        assertTrue("the deletion pass runs after the publish", deleted > publish)
        assertTrue("the deletion pass no longer sits in front of the read", deleted > read)
        println("PERF_APP_PUBLISH_FIRST_OK")
    }

    @Test fun theSavedCopyPaintsOnlyOverAnotherListsRows() {
        // drawer-fresh: a quiet tick, a new chat, a reply and the chat list Keep connected saved while the app was away change the shown rows
        // without rewriting History's saved copy, so the copy of the list already on screen is older than it and must not paint over it
        // (Root's demo run lost a just-answered chat; a cold start lost the reply Keep connected had saved).
        val refresh = body(vm, "fun refreshSessions(", "private fun watchSessions(")
        val quiet = body(vm, "private suspend fun refreshSessionsQuietly(", "/** D5: chats archived from this phone")
        val restore = body(vm, "private suspend fun restoreCachedOwner(", "private suspend fun restoreCachedSelection(")
        val switch = body(vm, "private fun switchProfile(", "private fun reloadCommandsAfterSwitch(")
        val returned = body(vm, "private suspend fun paintSavedList(", "private fun registerAssistantChat(")
        assertTrue("the copy is skipped for the list already shown", refresh.contains("?.takeIf { shownListKey != listKey || _ui.value.sessions.isEmpty() }"))
        assertTrue("a painted copy names its list", refresh.contains("if (savedCopy != null) shownListKey = listKey"))
        assertTrue("fresh rows name their list", refresh.indexOf("if (query.isBlank()) shownListKey = listKey") in 0 until refresh.indexOf("sessions = if (query.isBlank()) rows else it.sessions"))
        assertTrue("the read names its list as every painter does", refresh.contains("val listKey = historyListKey(scope, query, archived, threads, allProfiles)"))
        assertTrue("the tick names the plain list it shows", quiet.indexOf("shownListKey = historyListKey(scope, allProfiles = allProfiles)") in 0 until quiet.indexOf("it.copy(sessions = rows)"))
        assertTrue("a cold start's saved chat list is the plain list", restore.indexOf("shownListKey = historyListKey(scope)") > restore.indexOf("sessions = index?.rows(\"sessions\").orEmpty()"))
        assertTrue("a profile switch's saved chat list is the plain list", switch.indexOf("shownListKey = historyListKey(destinationAuth)") > switch.indexOf("sessions = index?.rows(\"sessions\").orEmpty()"))
        assertTrue("the return's saved chat list is the plain list", returned.indexOf("shownListKey = historyListKey(owner)") > returned.indexOf("it.copy(sessions = withArchivedHere("))
        println("DRAWER_FRESH_SAVED_COPY_OK")
    }
}
