package dev.hermes.android.push

import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** S3 battery rows on Keep connected: 193 (Hermes' profile list follows the poll answer's revision, not a five-minute timer). */
class BatteryS3KeepConnectedTest {
    private val origin = "https://native.example"
    private val owner = "owner"

    private fun cursors(vararg profiles: String): KeepConnectedCursors {
        val values = mutableMapOf<String, String>()
        return KeepConnectedCursors({ values[it] }, { key, value -> values[key] = value; true })
            .apply { profiles.forEach { reset(origin, owner, it, 0) } }
    }

    private fun event(id: String, kind: String) = JSONObject()
        .put("profile", "default").put("event_id", id).put("kind", kind).put("source_ref", "source")

    /** 193: the five-minute timer is gone: the list is read again when the revision changes, and not before. */
    @Test fun theProfileListIsStaleOnlyWhenTheRevisionChanges() {
        // Just read, same revision: nothing to do, however long ago the read was.
        assertEquals(false, keepConnectedProfilesStale(1_000L, 1_000L, "rev-a", "rev-a"))
        assertEquals(false, keepConnectedProfilesStale(1_000L, 2_000_000L, "rev-a", "rev-a"))
        // A revision the last read did not cover: read it again at once.
        assertEquals(true, keepConnectedProfilesStale(1_000L, 1_000L, "rev-b", "rev-a"))
        assertEquals(true, keepConnectedProfilesStale(1_000L, 1_000L, "rev-a", ""))
    }

    /** An older plugin carries no revision at all: the five-minute refresh is kept, so a renamed profile still arrives. */
    @Test fun anOlderPluginKeepsTheFiveMinuteRefresh() {
        assertEquals(false, keepConnectedProfilesStale(1_000L, 1_000L, "", ""))
        assertEquals(true, keepConnectedProfilesStale(1_000L, 1_000L + KEEP_CONNECTED_PROFILES_REFRESH_MILLIS, "", ""))
    }

    /** 193: every answer's revision reaches the service, which is what turns a change into a read of the list. */
    @Test fun eachAnswerReportsItsProfilesRevision() = runTest {
        val revisions = mutableListOf<String>()
        val poller = KeepConnectedPoller(
            origin, owner, cursors("default"), { listOf("default") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { _, _ -> KeepConnectedPage(listOf(event("quiet", "chat_changed")), 7, profilesRevision = "rev-a") },
            onEvent = { _, _ -> },
            onProfilesRevision = { revisions += it },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(listOf("rev-a"), revisions)
    }

    /** A page that carries no revision (an older plugin) reports nothing, so the service keeps its own fallback. */
    @Test fun aPageWithoutARevisionReportsNothing() = runTest {
        val revisions = mutableListOf<String>()
        val poller = KeepConnectedPoller(
            origin, owner, cursors("default"), { listOf("default") }, { "default" },
            nowMillis = { testScheduler.currentTime },
            poll = { _, _ -> KeepConnectedPage(listOf(event("quiet", "chat_changed")), 7) },
            onEvent = { _, _ -> },
            onProfilesRevision = { revisions += it },
        )

        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(emptyList<String>(), revisions)
    }
}
