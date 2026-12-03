package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.core.Scope
import dev.hermes.android.core.quietIndexDue
import dev.hermes.android.core.quietIndexWait
import dev.hermes.android.core.quietSessionRows
import dev.hermes.android.core.sameSessionRows
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.string
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The account-level list refresh that keeps every drawer row current, not only the open chat (SYNC-129). */
class QuietSessionSyncTest {
    private val scope = Scope("https://sync-fixture.invalid", "synthetic-owner", "work")
    private fun confirmed(vararg rows: JSONObject) =
        rows.associateByTo(mutableMapOf()) { "${scope.copy(profile = it.string("profile", scope.profile)).key}:${sessionRowId(it)}" }

    private fun row(id: String, title: String, count: Int, active: Double, profile: String = "work") =
        json("session_id" to id, "title" to title, "message_count" to count, "last_active" to active, "profile" to profile)

    @Test fun anotherChatsRowTakesTheServersTitleAndTime() {
        val shown = listOf(row("a", "Open chat", 4, 1_700_000_000.0), row("b", "Old title", 2, 1_700_000_100.0))
        val server = listOf(row("a", "Open chat", 4, 1_700_000_000.0), row("b", "Renamed chat", 3, 1_700_000_900.0))
        val confirmed = confirmed()
        assertEquals("Old title", quietSessionRows(shown, confirmed, scope)[1].getString("title"))
        val rows = quietSessionRows(server, confirmed, scope)
        assertEquals(listOf("a", "b"), rows.map { it.getString("session_id") })
        assertEquals("Renamed chat", rows[1].getString("title"))
        assertEquals(1_700_000_900.0, rows[1].getDouble("last_active"), 0.0)
        assertEquals("Open chat", rows[0].getString("title"))
    }

    @Test fun aNewerServerRowCanHaveFewerMessagesAfterAnUndoOnAnotherDevice() {
        val beforeUndo = row("b", "Before undo", 10, 1_700_000_100.0)
        val afterUndo = row("b", "Renamed after undo", 8, 1_700_000_900.0)
        val confirmed = confirmed()
        assertSame(beforeUndo, quietSessionRows(listOf(beforeUndo), confirmed, scope).single())
        assertSame(afterUndo, quietSessionRows(listOf(afterUndo), confirmed, scope).single())
    }

    @Test fun anOlderServerRowNeverReplacesANewerConfirmedRow() {
        val local = row("b", "Reply sent here", 5, 1_700_000_900.0)
        val older = row("b", "Reply sent here", 3, 1_700_000_100.0)
        val confirmed = confirmed(local)
        assertSame(local, quietSessionRows(listOf(older), confirmed, scope).single())
        assertSame(local, confirmed.values.single())
        val caughtUp = row("b", "Answer landed", 5, 1_700_000_100.0)
        assertSame(caughtUp, quietSessionRows(listOf(caughtUp), confirmed, scope).single())
        assertTrue(confirmed.isEmpty())
        // The same lower count is authoritative once the local confirmation has been acknowledged.
        assertSame(older, quietSessionRows(listOf(older), confirmed, scope).single())
    }

    @Test fun aLaterServerRowSupersedesEvenAnOutstandingConfirmation() {
        val local = row("b", "Reply sent here", 5, 1_700_000_100.0)
        val afterUndo = row("b", "Renamed after undo", 3, 1_700_000_900.0)
        val confirmed = confirmed(local)
        assertSame(afterUndo, quietSessionRows(listOf(afterUndo), confirmed, scope).single())
        assertTrue(confirmed.isEmpty())
    }

    @Test fun aChatCreatedHereThatHermesHasNotListedYetStays() {
        val created = row("new", "New conversation", 1, 1_700_001_000.0)
        val rows = quietSessionRows(listOf(row("a", "Open chat", 4, 1_700_000_000.0)), confirmed(created), scope)
        assertEquals(listOf("new", "a"), rows.map { it.getString("session_id") })
    }

    @Test fun aChatGoneFromTheServerLeavesTheList() {
        val shown = listOf(row("a", "Open chat", 4, 1_700_000_000.0), row("old", "Gone", 2, 1_700_000_100.0))
        val confirmed = confirmed(shown[1])
        quietSessionRows(shown, confirmed, scope)
        val rows = quietSessionRows(shown.take(1), confirmed, scope)
        assertEquals(listOf("a"), rows.map { it.getString("session_id") })
    }

    @Test fun anotherProfilesRowsAreNotMixedIn() {
        val other = row("a", "Other", 20, 1.0, profile = "personal")
        val confirmed = confirmed(other)
        val rows = quietSessionRows(listOf(row("a", "Open chat", 4, 1_700_000_000.0)), confirmed, scope)
        assertEquals(listOf("a"), rows.map { it.getString("session_id") })
        assertEquals("Open chat", rows.single().getString("title"))
        assertSame(other, confirmed.values.single())
    }

    @Test fun aSearchArchivedOrThreadListNeverGetsTheQuietTick() {
        fun due(foreground: Boolean = true, signedIn: Boolean = true, listOpen: Boolean = false, query: String = "", archived: Boolean = false, threads: Boolean = false, callActive: Boolean = false) =
            quietIndexDue(foreground, signedIn, listOpen, query, archived, threads, callActive)
        assertFalse(due(foreground = false))
        assertFalse(due(signedIn = false))
        assertFalse(due(listOpen = true, query = "invoice"))
        assertFalse(due(listOpen = true, archived = true))
        assertFalse(due(listOpen = true, threads = true))
        assertTrue(due(query = "invoice"))
        assertTrue(due(listOpen = true))
    }

    @Test fun aCallPausesTheTickAndTheReturnAfterItResumes() {
        assertFalse(quietIndexDue(foreground = true, signedIn = true, listOpen = true, query = "", archived = false, threads = false, callActive = true))
        assertTrue(quietIndexDue(foreground = true, signedIn = true, listOpen = true, query = "", archived = false, threads = false, callActive = false))
    }

    @Test fun aFailedTickWaitsLongerAndNeverPastAMinute() {
        assertEquals(10_000L, quietIndexWait(0))
        assertEquals(20_000L, quietIndexWait(1))
        assertEquals(40_000L, quietIndexWait(2))
        assertEquals(60_000L, quietIndexWait(3))
        assertEquals(60_000L, quietIndexWait(12))
        assertEquals(10_000L, quietIndexWait(-1))
    }

    @Test fun anUnchangedListStaysTheSameObjects() {
        val shown = listOf(row("a", "Open chat", 4, 1_700_000_000.0), row("b", "B", 2, 1_700_000_100.0))
        val same = listOf(row("a", "Open chat", 4, 1_700_000_000.0), row("b", "B", 2, 1_700_000_100.0))
        assertTrue(sameSessionRows(shown, same))
        assertFalse(sameSessionRows(shown, listOf(row("a", "Open chat", 4, 1_700_000_000.0), row("b", "Renamed", 2, 1_700_000_100.0))))
        assertFalse(sameSessionRows(shown, listOf(row("b", "B", 2, 1_700_000_100.0), row("a", "Open chat", 4, 1_700_000_000.0))))
        assertFalse(sameSessionRows(shown, shown.dropLast(1)))
        // The same content in fresh rows (what a tick re-reads) is the same list.
        assertTrue(sameSessionRows(shown, listOf(row("a", "Open chat", 4, 1_700_000_000.0), row("b", "B", 2, 1_700_000_100.0))))
    }
}
