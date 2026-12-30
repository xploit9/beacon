package dev.hermes.android.core

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BEACON_THREAD_SOURCE
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 188: every 10 s each profile made two to four full list reads with no ETag, while Hermes serves one (`sessions.py:167-204`). */
class QuietSessionListTest {
    private val origin = "https://quiet-list.example.test"
    private val query = mapOf("profile" to "default", "include_archived" to "0", "hidden_sources" to "telegram", "order" to "title")
    private class Chat(val id: String, val messages: Int = 2, val source: String = "cli")
    /** `GET /api/sessions` with Hermes' own defaults and filters (`sessions.py:291-333`): a word it does not know changes nothing. */
    private class Hermes(@Volatile var chats: List<Chat>) : Dispatcher() {
        /** The tag each list read came with. */
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var failsAfter = Int.MAX_VALUE
        override fun dispatch(request: RecordedRequest): MockResponse {
            val url = request.requestUrl!!
            fun word(name: String, default: String) = url.queryParameter(name) ?: default
            fun words(name: String) = word(name, "").split(',').filter(String::isNotBlank)
            if (url.encodedPath != "/api/sessions") return MockResponse().setResponseCode(404)
            val tag = request.getHeader("If-None-Match").orEmpty()
            seen += tag
            if (seen.size > failsAfter) return MockResponse().setResponseCode(500).setBody("""{"detail":"Synthetic outage"}""")
            if (word("order", "created") !in setOf("created", "recent")) return MockResponse().setResponseCode(400).setBody("""{"detail":"order must be one of: created, recent"}""")
            val listed = chats.filter { it.messages >= word("min_messages", "0").toInt() && it.source !in words("exclude_sources") && (words("sources").isEmpty() || it.source in words("sources")) }
                .drop(word("offset", "0").toInt()).take(word("limit", "20").toInt())
            val body = json("sessions" to JSONArray(listed.map { json("id" to it.id, "source" to it.source, "message_count" to it.messages) })).toString()
            val etag = "\"${body.hashCode()}\""
            return (if (tag == etag) MockResponse().setResponseCode(304) else MockResponse().setBody(body)).setHeader("ETag", etag)
        }
    }
    private val plain = (1..30).map { Chat("chat-$it") }
    private fun withHermes(chats: List<Chat>, block: suspend (BeaconClient, Hermes) -> Unit) = runBlocking {
        val hermes = Hermes(chats)
        val server = MockWebServer().apply { dispatcher = hermes; start() }
        val client = BeaconClient(AuthContext(origin, emptyList(), owner = "owner", profile = "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                val original = chain.request()
                chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()).build())
            }
        }
        try { block(client, hermes) } finally { client.closeNative(); server.shutdown() }
    }
    private fun List<JSONObject>?.ids() = this?.map(::sessionRowId)

    @Test fun theQuietTickAsksForA304AndKeepsTheDrawerRowsOnIt() = withHermes(plain) { client, hermes ->
        val tags = mutableMapOf<String, String>()
        assertEquals(plain.map { it.id }, quietSessionList(client, "key", query, tags).ids())
        assertEquals("no tag was known", setOf(""), hermes.seen.toSet())
        assertEquals("one page, not asked for twice, and the empty threads", 2, hermes.seen.size)
        hermes.seen.clear()

        var completeness: Boolean? = null
        assertNull("a 304 leaves the drawer's rows exactly as they are", quietSessionList(client, "key", query, tags) { completeness = it })
        assertNull("no new body can certify omitted rows", completeness)
        assertEquals("one read, with the stored tag", tags.values.toList(), hermes.seen.toList())

        hermes.seen.clear()
        quietSessionList(client, "key", query + ("hidden_sources" to ""), tags)
        assertEquals("another question goes out without the tag of this one", "", hermes.seen.first())
    }

    /** The chat Beacon made a row of its own for stands on Hermes too, empty: no list of the drawer's names it, so neither does a tick. */
    @Test fun aChangedTickHasTheDrawersRowsAndLeavesBeaconsOwnRow() =
        withHermes(listOf(Chat("empty", messages = 0), Chat("cron", source = "cron"), Chat("hidden", source = "telegram")) + plain) { client, _ ->
            val rows = quietSessionList(client, "key", query, mutableMapOf())!!
            assertEquals(client.get("/api/sessions", query).rows("sessions").ids(), rows.ids())
            assertEquals(plain.map { it.id }, rows.ids())
            val own = json("session_id" to "empty", "profile" to "default", "message_count" to 0, "unsent" to true)
            val confirmed = mutableMapOf("${client.scope.key}:empty" to own)
            assertEquals(listOf("empty") + plain.map { it.id }, quietSessionRows(rows, confirmed, client.scope).ids())
            assertTrue("still Beacon's to show", confirmed.values.single() === own)
        }

    @Test fun aLimitedAnswerCannotProveAnOmission() = withHermes(plain) { client, hermes ->
        var complete: Boolean? = null
        val tags = mutableMapOf<String, String>()
        quietSessionList(client, "key", query, tags) { complete = it }
        assertEquals(true, complete)
        hermes.chats = (1..201).map { Chat("chat-$it") }
        hermes.seen.clear()
        assertEquals(200, quietSessionList(client, "key", query, tags) { complete = it }?.size)
        assertEquals("two pages and the empty threads", 3, hermes.seen.size)
        assertEquals(false, complete)
    }

    @Test fun aggregateCompletenessCountsRowsBeforeDrawerFiltering() {
        val visible = json("id" to "one", "message_count" to 1, "source" to "cli")
        val empty = json("id" to "two", "message_count" to 0, "source" to "cli")
        val answer = json("profiles" to json("default" to json("sessions" to JSONArray(listOf(visible, empty)))))
        val read = dev.hermes.android.data.historyAllOutcome(200, answer.toString(), listOf("default"), "tag")
        val drawer = dev.hermes.android.data.historyAllForDrawer(read, 200, emptySet()) as dev.hermes.android.data.HistoryAllRead.Rows
        assertEquals(listOf("one"), drawer.rows.ids())
        assertEquals(mapOf("default" to 2), drawer.counts)
    }

    @Test fun rowsThatCouldNotBeReadAreAskedForAgain() = withHermes(plain) { client, hermes ->
        val tags = mutableMapOf<String, String>()
        quietSessionList(client, "key", query, tags)
        val known = tags.toMap()
        hermes.chats = listOf(Chat("newer"), Chat("thread", messages = 0, source = BEACON_THREAD_SOURCE)) + plain
        hermes.failsAfter = hermes.seen.size
        assertEquals(500, (runCatching { quietSessionList(client, "key", query, tags) }.exceptionOrNull() as? ApiFailure)?.status)
        assertEquals("the tag is still that of the rows on screen", known, tags)
        // Only the empty threads cannot be read: the new rows come, and the old tag asks again.
        hermes.failsAfter = hermes.seen.size + 1
        assertEquals("newer", quietSessionList(client, "key", query, tags).ids()?.first())
        assertEquals(known, tags)
        hermes.failsAfter = Int.MAX_VALUE
        hermes.seen.clear()
        val rows = quietSessionList(client, "key", query, tags).ids()!!
        assertEquals(known.values.single(), hermes.seen.first())
        assertTrue("the empty thread comes then", "thread" in rows)
        assertNotEquals(known, tags)
    }
}
