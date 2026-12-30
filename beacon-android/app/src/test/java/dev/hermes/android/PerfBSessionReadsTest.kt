package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.core.withUnreadableProfiles
import dev.hermes.android.ui.mergeHistoryProfileRows
import dev.hermes.android.data.ApiFailure
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.currentTime
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** Every profile of History is read at once, in profile order, under the drawer's existing skip and error rules. */
class PerfBSessionReadsTest {
    private fun listed(vararg ids: String) = json("sessions" to JSONArray(ids.map { json("id" to it) }))

    @Test fun failedProfilesKeepRowsUntilTheyAnswerOrLeaveTheCatalog() {
        fun row(profile: String, id: String) = json("profile" to profile, "id" to id)
        val current = row("main", "same")
        val prior = row("work", "same")
        val old = listOf(row("main", "old"), prior, row("gone", "removed"))
        val partial = listOf(current).withUnreadableProfiles(old, listOf("work"), "main")
        assertEquals(listOf(current, prior), partial)
        assertEquals(partial, partial.withUnreadableProfiles(old, listOf("work"), "main"))
        assertEquals(listOf(current), mergeHistoryProfileRows(partial, "work", emptyList(), "main"))
        assertEquals(listOf(current), listOf(current).withUnreadableProfiles(partial, emptyList(), "main"))
    }

    @Test fun aMissingProfileOrAReplyWithoutRowsCannotCertifyAnEmptyList() = runTest {
        val answer = readProfileSessions(listOf("main", "gone", "offline", "missing"), true, { true }) { profile ->
            when (profile) {
                "main" -> listed()
                "gone" -> throw ApiFailure(404, "Not found")
                "offline" -> throw java.io.IOException("Offline")
                else -> JSONObject()
            }
        }
        assertEquals(listOf("gone", "offline", "missing"), answer.second)
    }

    @Test fun aLegacyResultsListStillAnswersWhenSessionsIsEmpty() = runTest {
        val (rows, failed) = readProfileSessions(listOf("main"), true, { true }) {
            listed().put("results", JSONArray().put(json("id" to "legacy")))
        }
        assertEquals("legacy", rows.single().getString("id"))
        assertTrue(failed.isEmpty())
    }

    @Test(timeout = 30_000) fun profilesReadTogetherAndKeepTheirOrderAndPolicy() = runTest {
        // Three profiles, one round trip each: the slowest answer decides, not their sum.
        val started = currentTime
        val (rows, unreadable) = readProfileSessions(listOf("a", "b", "c"), allProfiles = true, current = { true }) { profile ->
            delay(100)
            listed("$profile-1", "$profile-2")
        }
        assertEquals("one round trip, not three", 100L, currentTime - started)
        assertEquals(listOf("a-1", "a-2", "b-1", "b-2", "c-1", "c-2"), rows.map { it.getString("id") })
        assertEquals(listOf("a", "b", "c"), rows.map { it.getString("profile") }.distinct())
        assertTrue(unreadable.isEmpty())

        // A profile whose gateway never ran is skipped, not named as unreadable (Hermes' own 503 wording).
        val skipped = readProfileSessions(listOf("main", "empty"), allProfiles = true, current = { true }) { profile ->
            if (profile == "empty") throw ApiFailure(503, "Session store is not initialized")
            listed("main-1")
        }
        assertEquals(listOf("main-1"), skipped.first.map { it.getString("id") })
        assertTrue(skipped.second.isEmpty())

        // One refused profile has a retry beside the healthy rows.
        val refused = readProfileSessions(listOf("main", "private"), allProfiles = true, current = { true }) { profile ->
            if (profile == "private") throw ApiFailure(403, "Forbidden")
            listed("main-1")
        }
        assertEquals(listOf("main-1"), refused.first.map { it.getString("id") })
        assertEquals(listOf("private"), refused.second)

        // Any other secondary failure keeps the other profiles' rows and names the profile once, in order.
        val unreadableRead = readProfileSessions(listOf("main", "broken", "other"), allProfiles = true, current = { true }) { profile ->
            when (profile) {
                "broken" -> throw ApiFailure(500, "Internal error")
                else -> listed("$profile-1")
            }
        }
        assertEquals(listOf("main-1", "other-1"), unreadableRead.first.map { it.getString("id") })
        assertEquals(listOf("broken"), unreadableRead.second)

        // One profile's ended sign-in still stops the whole read.
        val failed = runCatching {
            readProfileSessions(listOf("main", "other"), allProfiles = true, current = { true }) { profile ->
                if (profile == "other") throw ApiFailure(401, "Unauthorized") else listed("main-1")
            }
        }
        assertTrue("a 401 is thrown", failed.exceptionOrNull() is ApiFailure && (failed.exceptionOrNull() as ApiFailure).status == 401)

        // A superseded request reads nothing.
        val reads = AtomicInteger()
        val cancelled = readProfileSessions(listOf("a", "b"), allProfiles = true, current = { false }) { reads.incrementAndGet(); listed("x") }
        assertTrue(cancelled.first.isEmpty()); assertEquals(0, reads.get())
        assertEquals(listOf("a", "b"), cancelled.second)
        println("PERF_B_SESSION_READS_OK")
    }
}
