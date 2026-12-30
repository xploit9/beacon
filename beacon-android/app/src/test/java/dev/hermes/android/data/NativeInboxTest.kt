package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.copy
import dev.hermes.android.core.string
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class NativeInboxTest {
    @Test fun listUsesTheCanonicalMethodAndPreservesEveryFieldAndOrder() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val response = json(
            "items" to JSONArray(listOf(
                json(
                    "session_id" to "s-first",
                    "job_id" to "job-1",
                    "job_name" to "Nightly synthetic",
                    "delivered_at" to 10.5,
                    "preview" to "First preview",
                    "unread" to true,
                    "running" to false,
                ),
                json(
                    "session_id" to "s-second",
                    "job_id" to "job-2",
                    "job_name" to "Running synthetic",
                    "delivered_at" to 20.25,
                    "preview" to "Second preview",
                    "unread" to false,
                    "running" to true,
                ),
            )),
            "unread_count" to 7,
        )
        val inbox = NativeInbox { method, params ->
            calls += method to params.copy()
            response
        }

        val page = inbox.list()
        assertEquals("inbox.list", calls.single().first)
        assertEquals(0, calls.single().second.length())
        assertEquals(7, page.unreadCount)
        assertEquals(listOf("s-first", "s-second"), page.items.map { it.sessionId })
        val first = page.items[0]
        assertEquals("job-1", first.jobId)
        assertEquals("Nightly synthetic", first.jobName)
        assertEquals(10.5, first.deliveredAt, 0.0)
        assertEquals("First preview", first.preview)
        assertTrue(first.unread)
        assertFalse(first.running)
        val second = page.items[1]
        assertEquals("job-2", second.jobId)
        assertEquals("Running synthetic", second.jobName)
        assertEquals(20.25, second.deliveredAt, 0.0)
        assertEquals("Second preview", second.preview)
        assertFalse(second.unread)
        assertTrue(second.running)
    }

    @Test fun emptyAndMissingFieldsAreToleratedWithoutRecomputingTheBadge() = runBlocking {
        val empty = NativeInbox { _, _ -> json("items" to JSONArray(), "unread_count" to 3) }.list()
        assertTrue(empty.items.isEmpty())
        assertEquals(3, empty.unreadCount)

        val missing = NativeInbox { _, _ -> JSONObject() }.list()
        assertEquals(NativeInboxPage(emptyList(), 0), missing)

        val nullItem = JSONObject()
        listOf("session_id", "job_id", "job_name", "delivered_at", "preview", "unread", "running").forEach {
            nullItem.put(it, JSONObject.NULL)
        }
        val nulls = NativeInbox { _, _ ->
            json("items" to JSONArray(listOf(JSONObject(), nullItem)), "unread_count" to JSONObject.NULL)
        }.list()
        assertEquals(0, nulls.unreadCount)
        assertEquals(2, nulls.items.size)
        nulls.items.forEach {
            assertEquals(NativeInboxItem("", "", "", 0.0, "", false, false), it)
        }
    }

    @Test fun malformedContainersAndFieldTypesFailClearly() = runBlocking {
        val malformed = listOf(
            json("items" to JSONObject()),
            json("items" to JSONArray(listOf("bad"))),
            json("items" to JSONArray(), "unread_count" to "2"),
            json("items" to JSONArray(), "unread_count" to -1),
            json("items" to JSONArray(), "unread_count" to 1.5),
            json("items" to JSONArray(listOf(json("session_id" to 12)))),
            json("items" to JSONArray(listOf(json("unread" to "yes")))),
            json("items" to JSONArray(listOf(json("delivered_at" to "soon")))),
        )
        malformed.forEach { response ->
            val failure = runCatching { NativeInbox { _, _ -> response }.list() }.exceptionOrNull()
            assertNotNull("Expected malformed response to fail: $response", failure)
        }
    }

    @Test fun markReadSendsTheExactSessionAndBoolean() = runBlocking {
        val calls = mutableListOf<Pair<String, JSONObject>>()
        val inbox = NativeInbox { method, params ->
            calls += method to params.copy()
            json("session_id" to params.string("session_id"), "unread" to !params.getBoolean("read"))
        }

        val read = inbox.markRead("session-1")
        val unread = inbox.markRead("session-2", false)
        assertFalse(read.getBoolean("unread"))
        assertTrue(unread.getBoolean("unread"))
        assertEquals(listOf("inbox.read", "inbox.read"), calls.map { it.first })
        assertEquals("session-1", calls[0].second.string("session_id"))
        assertTrue(calls[0].second.getBoolean("read"))
        assertEquals("session-2", calls[1].second.string("session_id"))
        assertFalse(calls[1].second.getBoolean("read"))
        assertEquals(2, calls.size)
    }

    @Test fun rpcFailuresSurface() = runBlocking {
        val failure = IOException("synthetic offline")
        val inbox = NativeInbox { _, _ -> throw failure }
        assertSame(failure, runCatching { inbox.list() }.exceptionOrNull())
        assertSame(failure, runCatching { inbox.markRead("session-1") }.exceptionOrNull())
    }

    @Test fun blankSessionIdNeverReachesTheRpc() = runBlocking {
        var calls = 0
        val inbox = NativeInbox { _, _ -> calls++; JSONObject() }
        assertTrue(runCatching { inbox.markRead(" ") }.isFailure)
        assertEquals(0, calls)
    }
}
