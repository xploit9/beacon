package dev.hermes.android

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The quiet list refresh's wiring lives in the view model, which needs the phone's account and a running Hermes, so it is pinned in the
 * source as the assist tests are. The merge and cadence themselves are pure cases in [QuietSessionSyncTest].
 */
class QuietSessionSyncSourceTest {
    private val app = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile }) {
        "Run this check from the Beacon app, Android project or repository root."
    }
    private val vm by lazy { File(app, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText().replace("\r\n", "\n") }
    private fun section(from: String, to: String): String {
        assertTrue("Missing source marker: " + from, vm.contains(from))
        return vm.substringAfter(from).substringBefore(to, "")
    }
    private fun watch() = section("private fun watchSessions(active: BeaconClient) {", "    private suspend fun refreshSessionsQuietly(")
    private fun quiet() = section("private suspend fun refreshSessionsQuietly(active: BeaconClient) {", "    /** D5: chats archived")

    @Test fun theAccountWatchStartsWithStartupAndEndsWithIt() {
        assertTrue("Returning to the app restarts the account watch", "watchSessions(active)" in section("private fun prepareStartup() {", "\n    }\n"))
        assertTrue("Backgrounding, sign-out and origin changes cancel it", "sessionSync?.cancel()" in section("private fun cancelStartup() {", "\n    }\n"))
        assertTrue("The background path cancels startup work", "cancelStartup()" in section("fun foreground(active: Boolean) {", "    /** An update notification opens"))
    }

    @Test fun aTickOnlyRunsForThePlainListInFrontAndSignedIn() {
        assertTrue("A tick is gated on the foreground, the drawer's view and a call", "quietIndexDue(foreground, ui.authenticated, ui.showSessions, ui.query, sessionIndexArchived, sessionIndexThreads, app.calls.state.value.active)" in watch() && "if (!listLookDue())" in watch())
        assertTrue("An active call stops the tick between profile and preview requests", "!app.calls.state.value.active" in quiet())
        assertTrue("It reads the account's list, never a chat", "quietSessionList(profileClient" in quiet() &&
            "\"/api/sessions\"" in File(app, "src/main/java/dev/hermes/android/core/QuietSessionSync.kt").readText())
        assertTrue("One read of the current profile's list", "\"profile\" to profile" in quiet())
        assertTrue("The same view the drawer asks for", "\"include_archived\" to \"0\"" in quiet())
    }

    @Test fun aTickNeverShowsLoadingOrErrorsAndNeverTouchesTheOpenChat() {
        for (quietPath in listOf(watch() to "the watch loop", quiet() to "the list read")) {
            assertFalse("No loading row from " + quietPath.second, "historyLoading" in quietPath.first)
            assertFalse("No snackbar from " + quietPath.second, "fail(" in quietPath.first)
            assertFalse("No notice from " + quietPath.second, "notice(" in quietPath.first)
            assertFalse("The open chat is never written by " + quietPath.second, "_chat" in quietPath.first)
        }
        assertTrue("Only a complete answer clears a failed read", "historyError = if (complete) \"\" else state.historyError" in quiet())
        assertTrue("a 304 clears Retry like a changed list", "listed[profile] = rows" in quiet() &&
            "state.historyUnreadable.filterNot { it in listed" in quiet() && "if (rows != null) listed" !in quiet())
        // Control: the visible refresh still owns the loading row it always showed.
        assertTrue("The drawer's own refresh keeps its loading state", "historyLoading = true" in section("fun refreshSessions(query: String = _ui.value.query", "    private fun watchSessions"))
    }

    @Test fun aTickReusesTheIndexesRevisionGuardsAndConfirmedRows() {
        assertTrue("A drawer read that started meanwhile wins", "request == sessionIndexRequest" in quiet())
        assertTrue("A send confirmed meanwhile wins", "revision == sessionIndexRevision" in quiet())
        assertTrue("Confirmed rows are kept", "confirmedSessions" in quiet())
        assertTrue("A quiet read can retire confirmed rows for its own profile", "quietSessionRows(serverRows, remainingConfirmed, scope.copy(profile = profile))" in quiet())
        assertTrue("Confirmed rows retired off the main thread are removed only while still the same row", "confirmedAfter[key] !== row && confirmedSessions[key] === row" in quiet())
        assertTrue("A row change while the tick computes wins", "_ui.value.sessions !== shown" in quiet() && "archivedHere.values.toList() != archivedBefore" in quiet() && "confirmedSessions != confirmedBefore" in quiet())
        assertTrue("An unchanged list keeps its rows", "sameSessionRows(shown, rows)" in quiet())
        val own = section("fun refreshSessions(query: String = _ui.value.query", "    private fun watchSessions")
        assertTrue("A 304 never vouches for rows the drawer's own read put there: its tags go before a tick on its way is told to drop itself",
            own.indexOf("sessionIndexTags.clear()") in 0 until own.indexOf("++sessionIndexRequest"))
        assertFalse("A tick never rewrites the sign-in snapshot", "persistAuthIfCurrent" in quiet())
        assertFalse("A tick never takes the drawer's loading path", "refreshSessions(" in quiet())
    }

    @Test fun aFailedTickOnlyBacksOff() {
        assertTrue("A failed tick waits longer", "quietIndexWait(failures)" in watch())
        assertTrue("The loop keeps going after a transient failure", "failures + 1" in watch())
        assertTrue("The merge and the cadence are tested as pure functions", File(app, "src/test/java/dev/hermes/android/QuietSessionSyncTest.kt").isFile)
    }
}
