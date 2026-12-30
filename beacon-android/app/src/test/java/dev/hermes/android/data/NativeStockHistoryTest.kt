package dev.hermes.android.data

import dev.hermes.android.core.copy
import dev.hermes.android.core.string
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import dev.hermes.android.ui.ChatGlance
import dev.hermes.android.ui.ChatGlances
import dev.hermes.android.ui.rowsWithoutDot
import dev.hermes.android.ui.savedHistoryRow
import dev.hermes.android.core.sessionRowId
import dev.hermes.android.core.visibleSessionRows
import dev.hermes.android.core.resolveAttachmentReference
import dev.hermes.android.core.NativeReference
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import okio.ByteString
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/**
 * History on stock Hermes, with the optional Beacon plugin absent or failing.
 *
 * Every response below is a SYNTHETIC FIXTURE served by an interceptor. It stands in for the stock dashboard routes
 * the Hermes Relay reference uses (DashboardApiClient.listSessions / getSessionMessages):
 *  - GET /api/sessions?profile=&archived=exclude|only|include&exclude_sources=cron&min_messages=1&limit<=100&offset=   (Beacon keeps a 200-row window: 2x100)
 *  - GET /api/sessions/{id}?profile=                                                (metadata)
 *  - GET /api/sessions/{id}/messages?profile=&limit<=500&offset=&order=latest|oldest
 *    -> {session_id (the resolved compression descendant), profile, messages (chronological, ancestors included),
 *        pagination:{limit, offset, order, returned}}
 *  - GET /api/sessions/{id}/latest-descendant?profile= -> {requested_session_id, session_id, path:[root..tip], changed}
 * No content, identity or timing here comes from a real server.
 */
class NativeStockHistoryTest {
    /** Passive browsing must never open the native socket (no session.resume/history just to read). */
    private class SocketProbe(private val archiveListing: Boolean = false, private val shared: SharedGateway? = null, private val listing: (JSONObject) -> List<JSONObject> = { emptyList() }) : WebSocket.Factory {
        val opened = CopyOnWriteArrayList<Request>()
        val methods = CopyOnWriteArrayList<String>()
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            opened += request
            if (!archiveListing) throw IOException("fixture: passive history must not open the native socket")
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
                override fun send(text: String): Boolean {
                    val frame = JSONObject(text)
                    val method = frame.getString("method"); methods += method
                    check(method in setOf("client.capabilities", "session.list", "session.active_list")) { "Archive browsing must not resume or create agents" }
                    val params = frame.getJSONObject("params")
                    val result = when {
                        method == "client.capabilities" -> json()
                        shared != null -> shared.answer(method, params)
                        // The older gateway's words (tui_gateway/contracts/sessions.py SessionListParams).
                        params.keys().asSequence().any { it !in setOf("profile", "limit", "title", "include_hidden") } -> null
                        else -> json("sessions" to JSONArray(listing(params)))
                    }
                    listener.onMessage(this, json("jsonrpc" to "2.0", "id" to frame.getString("id")).apply {
                        if (result != null) put("result", result) else put("error", json("code" to 4001, "message" to "invalid_params"))
                    }.toString())
                    return true
                }
            }
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            listener.onMessage(socket, json("jsonrpc" to "2.0", "method" to "event", "params" to json("type" to "gateway.ready",
                "payload" to json("session_authority" to (shared != null)))).toString())
            return socket
        }
    }

    /** One chat of [SharedGateway]; an open one is in Hermes' memory. */
    private data class GatewayChat(val id: String, val started: Double, val active: Double, val hidden: Boolean, val open: Boolean, val read: Double? = null,
        val title: String = "Fixture", val source: String = "local", val ownActive: Double = active, val prompt: String = "", val messages: Int = 2, val voice: Boolean = false)

    /** Hermes' session authority as gateway/session_controls.py list_sessions and gateway/session_listing.py answer; null is its `invalid_params`. */
    private class SharedGateway(private val chats: List<GatewayChat>, private val owner: Boolean = true, private val picker: Boolean = true, private val search: Boolean = true) {
        val asked = CopyOnWriteArrayList<JSONObject>()
        private fun row(chat: GatewayChat) = json("session_id" to chat.id, "id" to chat.id, "title" to chat.title, "source" to chat.source, "started_at" to chat.started, "message_count" to chat.messages, "running" to false)
        fun answer(method: String, params: JSONObject): JSONObject? {
            asked += params
            if (!picker && params.has("picker") || !search && params.has("query")) return null
            val words = params.keys().asSequence().toSet() - "profile"
            if (method == "session.active_list") return if ((words - "current_session_id").isEmpty()) json("sessions" to JSONArray(chats.filter { it.open }.map(::row))) else null
            val limit = if (params.has("limit")) params.getInt("limit") else 200
            val scope = params.optString("scope", "live")
            if ((words - setOf("limit", "title", "include_hidden", "scope", "workspace", "picker", "query", "cursor")).isNotEmpty() || limit !in 1..200 ||
                scope !in setOf("live", "stored") || "title" in words && "scope" in words || scope == "live" && ("cursor" in words || "query" in words)) return null
            val listed = chats.filter { it.open == (scope == "live") && (params.optBoolean("include_hidden") || !it.hidden) }
            fun row(chat: GatewayChat) = this.row(chat).apply { if (params.optBoolean("picker")) put("last_active_at", chat.active).put("pinned", false) }
            if (scope == "live") return json("sessions" to JSONArray(listed.sortedByDescending { it.started }.take(limit).map(::row)), "scope" to scope)
            if (!owner) return json("sessions" to JSONArray(), "scope" to scope, "next_cursor" to null)
            // The store's matching folds only A to Z on either side; a cursor stands for its own words alone.
            fun small(text: String) = text.map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")
            val query = small(params.optString("query").trim())
            val found = listed.filter { query in small(it.title) || query in small(it.id) }
            val from = params.optString("cursor", "0/$query").split("/", limit = 2).also { if (it[1] != query) return null }[0].toInt()
            return json("sessions" to JSONArray(found.sortedByDescending { it.active }.drop(from).take(limit).map(::row)), "scope" to scope,
                "next_cursor" to "${from + limit}/$query".takeIf { from + limit < found.size })
        }
    }

    /** The Archived list, or its calendar with [since], over [gateway]; each chat's own row says whether it is hidden. */
    private suspend fun archivedOver(chats: List<GatewayChat>, gateway: SharedGateway, since: Long? = null, stock: Stock = Stock(), saved: List<JSONObject> = emptyList(),
        query: String = "", threads: Boolean = false, hits: List<String> = emptyList(), part: (suspend (List<JSONObject>, Double?) -> Unit)? = null): JSONObject {
        val byId = chats.associateBy { it.id }
        stock.archived = emptyList()
        stock.override = { r -> if (r.url.encodedPath == "/api/sessions/search") 200 to json("results" to JSONArray(hits.map { contentHit(it) })).toString() else byId[r.url.encodedPath.removePrefix("/api/sessions/")]?.let { 200 to json("id" to it.id, "session_id" to it.id, "profile" to "work", "title" to it.title, "source" to it.source, "system_prompt" to it.prompt, "model_config" to it.prompt,
            "message_count" to it.messages, "started_at" to it.started, "last_active" to it.ownActive, "last_read_at" to it.read, "created_source" to "desktop", "hidden" to it.hidden).apply { if (it.voice) put("_voice_chat", true) }.toString() } }
        return client(stock, SocketProbe(archiveListing = true, shared = gateway)).apply { savedArchived = saved; archivedPart = part }.get(if (query.isBlank()) "/api/sessions" else "/api/sessions/search", mapOf("profile" to "work", "include_archived" to "1", "q" to query, "view" to if (threads) "threads" else "") +
            if (since == null) emptyMap() else mapOf("since" to "$since", "pages" to "20"))
    }

    @Test fun aClosedArchivedChatStandsInArchived() = runBlocking<Unit> {
        val chats = listOf(GatewayChat("open-shown", 40.0, 90.0, hidden = false, open = true), GatewayChat("open-hidden", 30.0, 80.0, hidden = true, open = true),
            GatewayChat("closed-shown", 20.0, 70.0, hidden = false, open = false), GatewayChat("closed-hidden", 10.0, 60.0, hidden = true, open = false))
        val stock = Stock(); val gateway = SharedGateway(chats)
        assertEquals(listOf("open-hidden", "closed-hidden"), ids(archivedOver(chats, gateway, stock = stock)))
        assertEquals("the live and the stored list, each with and without the hidden ones", 4, gateway.asked.size)
        assertEquals("only the hidden ones are read by id", 2, stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/") })
        assertEquals("a sign-in Hermes answers with an empty stored list keeps what the live one says", listOf("open-hidden"), ids(archivedOver(chats, SharedGateway(chats, owner = false))))
    }

    @Test fun theArchivedCalendarLoadsAndFindsAnOldChatUsedLately() = runBlocking<Unit> {
        // Begun first and used last: Hermes lists the open ones by their start.
        val open = (0 until 100).map { GatewayChat("open-$it", 2_000_000.0 - it, if (it == 99) 1_999_999.0 else 1_000.0 - it, hidden = true, open = true) }
        val closed = (0 until 300).map { GatewayChat("closed-$it", 500.0, 1_900_000.0 - it * 1_000, hidden = true, open = false) }
        val stock = Stock(); val gateway = SharedGateway(open + closed)
        val found = ids(archivedOver(open + closed, gateway, since = 1_800_000L, stock = stock))
        assertTrue("the old chat used lately is on its day", "open-99" in found)
        assertTrue("every closed chat since the first day is there", found.containsAll((0..100).map { "closed-$it" }))
        assertTrue(gateway.asked.all { it.getInt("limit") <= 200 })
        assertEquals("of the open and the closed ones only those used since the first day are read", 102, stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/") })
    }

    @Test fun aSecondVisitReadsOnlyTheRowsThatCanBeNew() = runBlocking<Unit> {
        val chats = (0 until 200).map { GatewayChat("chat-$it", 500.0, 2_000_000_000.0 - it, hidden = true, open = it < 20, read = if (it % 2 == 0) 2_000_005_000.0 else null) }
        suspend fun visit(now: List<GatewayChat>, saved: List<JSONObject>, picker: Boolean = true): Triple<JSONObject, List<String>, Int> {
            val stock = Stock(); val gateway = SharedGateway(now, picker = picker)
            val answer = archivedOver(now, gateway, stock = stock, saved = saved)
            return Triple(answer, stock.requests.map { it.url.encodedPath }.filter { it.startsWith("/api/sessions/chat-") }, gateway.asked.size)
        }
        val first = visit(chats, emptyList())
        assertEquals(200, first.second.size)
        val saved = first.first.rows("sessions")
        val second = visit(chats, saved)
        assertEquals("nothing changed: the lists alone", emptyList<String>() to 4, second.second to second.third)
        assertEquals(ids(first.first), ids(second.first))
        assertEquals(saved.map { it.opt("last_read_at") }, second.first.rows("sessions").map { it.opt("last_read_at") })
        assertTrue("the corner stays", second.first.rows("sessions").all { it.string("created_source") == "desktop" && it.getBoolean("archived") })
        val moved = chats.map { if (it.id == "chat-30") it.copy(active = 2_000_000_100.0) else it }
        assertEquals("a chat used since is read again", listOf("/api/sessions/chat-30"), visit(moved, saved).second)
        val unread = saved.map { if (it.string("session_id") == "chat-3") it.copy().put("last_read_at", 0.0) else it }
        val glances = ChatGlances(base = mapOf("work" to 1_999_999_997_500L), rows = mapOf("work:chat-1" to ChatGlance(seen = 1_999_999_999_500L)))
        assertEquals("one marked unread and those used since this phone looked are read again, never tracked by Hermes or not",
            setOf("chat-3"), visit(chats, rowsWithoutDot(unread, glances, "work")).second.map { it.substringAfterLast('/') }.toSet())
        val later = ChatGlances(base = mapOf("work" to 1_999_999_997_500L))
        assertEquals(setOf("chat-1", "chat-3"), visit(chats, rowsWithoutDot(unread, later, "work")).second.map { it.substringAfterLast('/') }.toSet())
        val earlier = visit(chats, saved, picker = false)
        assertEquals("a Hermes that refuses picker is asked without it", 200 to ids(first.first), earlier.second.size to ids(earlier.first))
    }

    @Test fun moreHiddenChatsThanOneListHoldsAreAllFound() = runBlocking<Unit> {
        val closed = (0 until 450).map { GatewayChat("closed-$it", 500.0, 1_900_000.0 - it, hidden = true, open = false) }
        assertEquals("the calendar follows the cursor to the end", closed.map { it.id }.toSet(), ids(archivedOver(closed, SharedGateway(closed), since = 0L)).toSet())
        assertEquals("the list shows the newest", closed.take(200).map { it.id }, ids(archivedOver(closed, SharedGateway(closed))))
        val open = (0 until 230).map { GatewayChat("open-$it", 2_000.0 - it, 2_000.0 - it, hidden = it % 2 == 1, open = true) }
        assertEquals("open ones past Hermes' own limit too", open.filter { it.hidden }.map { it.id }, ids(archivedOver(open, SharedGateway(open))))
    }

    @Test fun archivedStandsAsEachPageComes() = runBlocking<Unit> {
        // One in four is hidden, and none of the first 300: the page that shows the first one is not the first.
        val chats = (0 until 900).map { GatewayChat("chat-$it", 500.0, 2_000_000.0 - it, hidden = it >= 300 && it % 4 == 0, open = false) }
        val stock = Stock(); val gateway = SharedGateway(chats)
        val parts = mutableListOf<Pair<Int, List<String>>>()
        val whole = ids(archivedOver(chats, gateway, stock = stock) { part, _ -> if (part.isNotEmpty()) parts += gateway.asked.size to part.map(::sessionRowId) })
        assertEquals(chats.filter { it.hidden }.map { it.id }, whole)
        assertEquals("the first ones stand after two pages of each list, not after all", 6, parts.first().first)
        assertEquals("the parts together are the whole answer", whole, parts.flatMap { it.second })
        assertEquals("no chat that is not hidden is read by id", whole.size, stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/") })
        val pages = mutableListOf<Pair<Int, Double>>()
        archivedOver(chats, SharedGateway(chats), since = 1L) { part, to -> if (to != null) pages += part.size to to }
        assertEquals("the calendar takes each page once, with how far back it reaches", listOf(0 to 1_999_801.0, 25 to 1_999_601.0, 50 to 1_999_401.0, 50 to 1_999_201.0, 25 to 1_999_101.0), pages)
        val left = SharedGateway(chats)
        val stopped = runCatching { archivedOver(chats, left) { part, _ -> if (part.isNotEmpty()) throw kotlinx.coroutines.CancellationException("left") } }
        assertTrue(stopped.isFailure)
        assertEquals("a list he left asks for no more pages", 6, left.asked.size)
        val many = (0 until 700).map { GatewayChat("many-$it", 500.0, 2_000_000.0 - it, hidden = it % 2 == 0, open = false) }
        val enough = SharedGateway(many)
        assertEquals(200, archivedOver(many, enough).rows("sessions").size)
        assertEquals("two hundred hidden ones are enough", 6, enough.asked.size)
    }

    @Test fun aSearchInArchivedAsksHermesForItsWords() = runBlocking<Unit> {
        val named = mapOf(300 to "Ticket", 900 to "Invoice for Sara", 1_500 to "\u00DCber plans")
        val chats = (0 until 2_600).map { GatewayChat("chat-$it", 500.0, 2_000_000.0 - it, hidden = it % 2 == 0, open = it < 100, title = named[it] ?: "Fixture") }
        suspend fun search(query: String, gateway: SharedGateway = SharedGateway(chats)): Triple<List<String>, Int, Int> {
            val stock = Stock()
            val found = ids(archivedOver(chats, gateway, stock = stock, query = query))
            return Triple(found, gateway.asked.size, stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/chat-") })
        }
        assertEquals("one page of each list, and the found chat's own row", Triple(listOf("chat-900"), 4, 1), search("invoice"))
        assertEquals("a capital Hermes does not write small", listOf("chat-1500"), search("\u00FCber").first)
        val earlier = SharedGateway(chats, search = false)
        assertEquals("a Hermes that refuses the words is read to its last page", listOf("chat-300"), search("ticket", earlier).first)
        assertTrue("the open ones take no words", SharedGateway(chats).also { search("invoice", it) }.asked.none { it.optString("scope", "live") == "live" && it.has("query") })
    }

    @Test fun aTitleOlderThanTheListsWindowIsFound() = runBlocking<Unit> {
        val named = mapOf(150 to "Invoice of May", 700 to "Compare invoices", 701 to "Invoice, hidden", 702 to "Invoice check", 703 to "\u041F\u0440\u0438\u0432\u0435\u0442, \u043C\u0438\u0440", 2_500 to "Old INVOICE")
        val chats = (0 until 2_600).map { GatewayChat("active-$it", 500.0, 2_000_000_000.0 - it * 3600, hidden = it == 701, open = false,
            title = named[it] ?: "Fixture", source = if (it == 702) "cron" else "local") }
        suspend fun search(query: String, gateway: SharedGateway = SharedGateway(chats), count: Int = 2_600): Triple<List<String>, Int, Stock> {
            val stock = Stock()
            val rows = Stock.rows("active", count).mapIndexed { index, row -> row.put("title", chats[index].title).put("last_active", chats[index].active) }
            stock.override = { r -> when {
                r.url.encodedPath == "/api/sessions/search" -> 200 to json("results" to JSONArray().put(contentHit("text-hit"))).toString()
                r.url.encodedPath != "/api/sessions" || r.url.queryParameter("sources") != null -> null
                else -> 200 to json("sessions" to JSONArray(rows.drop(r.url.queryParameter("offset")?.toInt() ?: 0).take(r.url.queryParameter("limit")!!.toInt()))).toString()
            } }
            val answer = client(stock, SocketProbe(archiveListing = true, shared = gateway))
                .get("/api/sessions/search", mapOf("profile" to "work", "include_archived" to "0", "q" to query, "titles_only" to "1"))
            return Triple(ids(answer), gateway.asked.size, stock)
        }
        val (found, asked, stock) = search("invoice")
        assertEquals("the hidden chat and the schedule's run stay out", listOf("active-150", "active-700", "active-2500"), found)
        assertEquals("one question for all the older ones", 1, asked)
        assertTrue("and no chat is read for it", stock.requests.none { it.url.encodedPath.startsWith("/api/sessions/") })
        assertEquals("a word Hermes cannot write small", listOf("active-703"), search("\u043F\u0440\u0438\u0432\u0435\u0442").first)
        assertEquals("a list that ends holds every title already", Triple(listOf("active-150"), 0, true), search("invoice", count = 180).let { Triple(it.first, it.second, it.third.requests.none { r -> r.url.encodedPath == "/api/sessions/search" }) })
        assertEquals("a Hermes that refuses the words answers with its message search", listOf("active-150", "text-hit"), search("invoice", SharedGateway(chats, search = false)).first)
    }

    @Test fun aSingleLetterOlderTitleIsFoundInEitherCase() = runBlocking<Unit> {
        val named = mapOf(703 to "CAFÉ", 704 to "Café") // The newer one is found by the second question.
        val chats = (0 until 2_600).map { GatewayChat("active-$it", 500.0, 2_000_000_000.0 - it * 3600, hidden = false, open = false, title = named[it] ?: "Fixture") }
        val gateway = SharedGateway(chats)
        suspend fun search(query: String): List<String> {
            val stock = Stock()
            val rows = Stock.rows("active", 2_600).mapIndexed { index, row -> row.put("title", chats[index].title).put("last_active", chats[index].active) }
            stock.override = { r -> when {
                r.url.encodedPath == "/api/sessions/search" -> 200 to json("results" to JSONArray().put(contentHit("text-hit"))).toString()
                r.url.encodedPath != "/api/sessions" || r.url.queryParameter("sources") != null -> null
                else -> 200 to json("sessions" to JSONArray(rows.drop(r.url.queryParameter("offset")?.toInt() ?: 0).take(r.url.queryParameter("limit")!!.toInt()))).toString()
            } }
            val answer = client(stock, SocketProbe(archiveListing = true, shared = gateway))
                .get("/api/sessions/search", mapOf("profile" to "work", "include_archived" to "0", "q" to query, "titles_only" to "1"))
            return ids(answer)
        }
        assertEquals(listOf("active-703", "active-704"), search("é"))
        assertEquals(listOf("active-703", "active-704"), search("É"))
    }

    @Test fun twoChatsWithTheSameTitleAndTimeBothStay() = runBlocking<Unit> {
        val twins = setOf(150, 700)
        val chats = (0 until 2_600).map { index -> GatewayChat("active-$index", 123.0, 2_000_000_000.0 - index * 3600, hidden = false, open = false,
            title = if (index in twins) "Twin" else "Fixture") }
        val stock = Stock()
        val rows = Stock.rows("active", 2_600).mapIndexed { index, row -> row.put("title", chats[index].title).put("started_at", chats[index].started).put("last_active", chats[index].active) }
        stock.override = { r -> when {
            r.url.encodedPath == "/api/sessions/search" -> 200 to json("results" to JSONArray().put(contentHit("text-hit"))).toString()
            r.url.encodedPath != "/api/sessions" || r.url.queryParameter("sources") != null -> null
            else -> 200 to json("sessions" to JSONArray(rows.drop(r.url.queryParameter("offset")?.toInt() ?: 0).take(r.url.queryParameter("limit")!!.toInt()))).toString()
        } }
        val answer = client(stock, SocketProbe(archiveListing = true, shared = SharedGateway(chats)))
            .get("/api/sessions/search", mapOf("profile" to "work", "include_archived" to "0", "q" to "twin", "titles_only" to "1"))
        assertEquals(listOf("active-150", "active-700"), ids(answer))
    }

    @Test fun aSearchTypedOnEndsTheOneBefore() = runBlocking<Unit> {
        val chats = (0 until 900).map { GatewayChat("chat-$it", 500.0, 2_000_000.0 - it, hidden = true, open = false, title = "Invoice $it") }
        val stock = Stock(); val gateway = SharedGateway(chats)
        assertTrue(runCatching { archivedOver(chats, gateway, stock = stock, query = "invoice") { part, _ -> if (part.isNotEmpty()) throw kotlinx.coroutines.CancellationException("typed on") } }.isFailure)
        assertEquals("no further page", 4, gateway.asked.size)
        assertEquals("one part of the rows", 50, stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/chat-") })
        val none = Stock()
        var calls = 0
        assertTrue(runCatching { archivedOver(chats, SharedGateway(chats), stock = none, query = "nowhere") { _, _ -> if (++calls == 4) throw kotlinx.coroutines.CancellationException("typed on") } }.isFailure)
        assertEquals("nor the words inside the messages", 0, none.requests.count { it.url.encodedPath == "/api/sessions/search" })
    }

    @Test fun aCyrillicSearchReadsEveryPageAndAnOlderOneStops() = runBlocking<Unit> {
        val word = "\u041F\u0440\u0438\u0432\u0435\u0442"
        val chats = (0 until 800).map { GatewayChat("chat-$it", 500.0, 2_000_000.0 - it, hidden = it == 799, open = false,
            title = if (it == 799) word else "Fixture") }
        val gateway = SharedGateway(chats); val stock = Stock()
        assertEquals("the word Hermes cannot compare is still found", listOf("chat-799"), ids(archivedOver(chats, gateway, stock = stock, query = word)))
        assertTrue("Hermes is not asked for words it cannot compare", gateway.asked.none { it.has("query") })
        assertEquals("the whole stored list is read", 4, gateway.asked.count { it.optString("scope") == "stored" && it.optBoolean("include_hidden") })
        assertEquals("only the hidden chat's own row is checked", 1, stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/chat-") })
        val archive = chats.map { it.copy(hidden = true) }; val rows = Stock()
        assertEquals("also behind hundreds of other hidden chats", listOf("chat-799"), ids(archivedOver(archive, SharedGateway(archive), stock = rows, query = word)))
        assertEquals("whose own rows are not read", 1, rows.requests.count { it.url.encodedPath.startsWith("/api/sessions/chat-") })
        val left = SharedGateway(chats); val older = Stock()
        assertTrue(runCatching {
            archivedOver(chats, left, stock = older, query = word) { _, _ ->
                if (left.asked.count { it.optString("scope") == "stored" && it.optBoolean("include_hidden") } >= 2) throw kotlinx.coroutines.CancellationException("typed on")
            }
        }.isFailure)
        assertEquals("typing again ends the older search at its next page", 2, left.asked.count { it.optString("scope") == "stored" && it.optBoolean("include_hidden") })
        assertEquals("and its messages are not searched", 0, older.requests.count { it.url.encodedPath == "/api/sessions/search" })
    }

    @Test fun aChatAnotherViewShowsIsNotReadById() = runBlocking<Unit> {
        val chats = (0 until 450).map { GatewayChat("chat-$it", 500.0, 2_000_000.0 - it, hidden = true, open = it < 20, source = if (it % 150 == 0) "phone" else "local", messages = if (it == 1) 0 else 2, title = if (it == 1) "" else "Fixture") }
        val stock = Stock()
        assertEquals(listOf("chat-0", "chat-150", "chat-300"), ids(archivedOver(chats, SharedGateway(chats), stock = stock, threads = true)))
        assertEquals("three threads, three rows", 3, stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/chat-") })
        val all = Stock()
        archivedOver(chats, SharedGateway(chats), since = 1L, stock = all)
        assertTrue("nor an empty one without a name", all.requests.none { it.url.encodedPath == "/api/sessions/chat-1" })
    }

    @Test fun aChatOfVoiceAloneStandsInArchived() = runBlocking<Unit> {
        val chats = listOf(true, false).flatMap { open -> listOf(GatewayChat("voice-$open", 40.0, 90.0, hidden = true, open = open, title = "Trip", messages = 0, voice = true),
            GatewayChat("empty-$open", 30.0, 80.0, hidden = true, open = open, title = "Draft", messages = 0)) }
        val rows = archivedOver(chats, SharedGateway(chats)).rows("sessions")
        assertEquals(setOf("voice-true", "voice-false"), rows.map(::sessionRowId).toSet())
        assertEquals("from the saved copy too", setOf("voice-true", "voice-false"), ids(archivedOver(chats, SharedGateway(chats), saved = rows.map(::savedHistoryRow))).toSet())
    }

    @Test fun savedArchivedRowsAreLightAndStillAnswer() = runBlocking<Unit> {
        val chats = (0 until 200).map { GatewayChat("chat-$it", 500.0, 2_000_000.0 - it, hidden = true, open = false) }
        // Hermes' own row is about 1.9 KB without its prompt.
        val whole = archivedOver(chats, SharedGateway(chats)).rows("sessions").map { it.copy().put("tool_names", "synthetic ".repeat(140)) }
        val light = whole.map(::savedHistoryRow)
        assertTrue("five full profiles fit in one copy", light.sumOf { it.toString().length + 1 } * 5 < ScreenCache.MAX_ENTRY_BYTES)
        val stock = Stock()
        val again = archivedOver(chats, SharedGateway(chats), stock = stock, saved = light)
        assertEquals("nothing is read again for what was left out", 0 to whole.map(::sessionRowId), stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/chat-") } to ids(again))
        val old = whole.map { it.copy().put("system_prompt", "synthetic").put("model_config", "{}") }
        assertTrue("a copy of an earlier version loses its prompts", archivedOver(chats, SharedGateway(chats), saved = old).rows("sessions").none { it.has("system_prompt") || it.has("model_config") })
    }

    @Test fun whatHermesHidesByItselfIsNotArchived() = runBlocking<Unit> {
        val chats = listOf(true, false).flatMap { open -> listOf(GatewayChat("bot-$open", 40.0, 90.0, hidden = true, open = open, title = "Bot Chat"),
            GatewayChat("room-$open", 30.0, 80.0, hidden = true, open = open, title = "Group: fixture", source = "bot_room"), GatewayChat("mine-$open", 20.0, 70.0, hidden = true, open = open)) }
        assertEquals(setOf("mine-true", "mine-false"), ids(archivedOver(chats, SharedGateway(chats))).toSet())
        assertEquals("nor by the words inside it", setOf("mine-true", "mine-false"), ids(archivedOver(chats, SharedGateway(chats), query = "Venice", hits = chats.map { it.id })).toSet())
    }

    @Test fun archivedChatsWithLongPromptsFitInTheSavedCopy() = runBlocking<Unit> {
        val chats = (0 until 200).map { GatewayChat("chat-$it", 500.0, 2_000_000.0 - it, hidden = true, open = false, prompt = "synthetic ".repeat(2_000)) }
        val rows = archivedOver(chats, SharedGateway(chats)).rows("sessions")
        assertEquals(200, rows.size)
        val scope = dev.hermes.android.core.Scope("https://fixture.example.com", "owner", "work")
        val cache = ScreenCache({ null }, { _, _ -> }, { _ -> }, this, quietMs = 0)
        cache.open(scope)
        cache.put(scope, "history-filter", "archived", 1L, json("sessions" to JSONArray(rows)))
        assertEquals("the next visit has its rows at once", 200, cache.exact(scope, "history-filter", "archived")?.value?.rows("sessions")?.size)
    }

    @Test fun aChatInSegmentsKeepsTheDayItWasLastUsed() = runBlocking<Unit> {
        val chats = (0 until 120).map { GatewayChat("chat-$it", 500.0, 2_000_000.0 - it, hidden = true, open = false, ownActive = if (it == 0) 1_000.0 else 2_000_000.0 - it) }
        val calendar = archivedOver(chats, SharedGateway(chats), since = 1_500_000L).rows("sessions")
        assertEquals("its first segment's old time does not end the reading", 120, calendar.size)
        assertEquals(2_000_000.0, calendar.first { sessionRowId(it) == "chat-0" }.getDouble("last_active"), 0.0)
        val stock = Stock()
        archivedOver(chats, SharedGateway(chats), stock = stock, saved = calendar)
        assertEquals("and it is not read at every visit", 0, stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/") })
    }

    private class Stock {
        var active: List<JSONObject> = rows("active", 3)
        var archived: List<JSONObject> = rows("archived", 2)
        var messages: List<JSONObject> = listOf(
            json("id" to 41L, "role" to "user", "content" to "fixture question", "timestamp" to 1_000L),
            json("role" to "assistant", "content" to "fixture answer", "tool_calls" to JSONArray().put(json("id" to "call-1", "name" to "terminal"))),
            json("role" to "tool", "content" to "fixture tool output", "tool_call_id" to "call-1", "timestamp" to 1_002L),
        )
        var listEnvelope = "sessions"
        /** Simulates a row moving between pages: page 2 starts one row early. */
        var shiftSecondPage = false
        var pluginStatus = 500
        /** When set, `stored-a` was compressed: /messages resolves to this descendant (ancestors included). */
        var compressedTip: String? = null
        /** Overrides the latest-descendant chain body for `stored-a`. */
        var chain: JSONObject? = null
        /** The optional voice archive never answers until its call is cancelled. */
        var hangVoice = false
        val voiceStarted = java.util.concurrent.CountDownLatch(1)
        @Volatile var voiceCancelled = false
        /** Path-specific override: (status, raw body). */
        var override: (Request) -> Pair<Int, String>? = { null }
        val requests = CopyOnWriteArrayList<Request>()

        fun respond(request: Request): Pair<Int, String> {
            requests += request
            override(request)?.let { return it }
            val url = request.url
            val path = url.encodedPath
            if (path == CANONICAL_TICKET_PATH) return 404 to json("detail" to "Not Found").toString()
            if (path == "/api/auth/ws-ticket") return 200 to json("ticket" to "fixture-ticket").toString()
            if (path.startsWith("/api/plugins/")) return pluginStatus to json("detail" to "fixture optional plugin failure").toString()
            val profile = url.queryParameter("profile")
            if (path == "/api/sessions") {
                val limit = url.queryParameter("limit")?.toIntOrNull() ?: 20
                if (limit !in 1..100) return 422 to json("detail" to "limit must be <= 100").toString()
                val minMessages = url.queryParameter("min_messages")?.toIntOrNull() ?: 0
                val rows = when (url.queryParameter("archived") ?: "exclude") {
                    "exclude" -> active; "only" -> archived; "include" -> active + archived
                    else -> return 422 to json("detail" to "bad archived").toString()
                }.filter { it.optInt("message_count") >= minMessages }
                var offset = url.queryParameter("offset")?.toIntOrNull() ?: 0
                if (shiftSecondPage && offset > 0) offset -= 1
                val page = rows.drop(offset).take(limit)
                return 200 to json(listEnvelope to JSONArray(page), "total" to rows.size).toString()
            }
            val match = Regex("/api/sessions/([^/]+)(/messages(?:/around)?|/latest-descendant)?").matchEntire(path) ?: return 404 to json("detail" to "Not Found").toString()
            val id = match.groupValues[1]
            if ((active + archived).none { it.getString("id") == id } && id != "stored-a" && id != "empty-draft") return 404 to json("detail" to "Session not found").toString()
            val all = if (id == "empty-draft") emptyList() else messages
            val tip = compressedTip?.takeIf { id == "stored-a" }
            if (match.groupValues[2].isEmpty()) {
                return 200 to json("id" to id, "session_id" to id, "profile" to profile, "title" to "Fixture title", "message_count" to all.size, "last_active" to all.size).toString()
            }
            if (match.groupValues[2] == "/latest-descendant") {
                chain?.takeIf { id == "stored-a" }?.let { return 200 to it.toString() }
                return 200 to (if (tip == null) json("requested_session_id" to id, "session_id" to id, "path" to JSONArray().put(id), "changed" to false)
                    else json("requested_session_id" to id, "session_id" to tip, "path" to JSONArray().put(id).put("stored-a-mid").put(tip), "changed" to true)).toString()
            }
            val limit = url.queryParameter("limit")?.toIntOrNull() ?: 100
            if (limit !in 1..500) return 422 to json("detail" to "limit must be <= 500").toString()
            val offset = url.queryParameter("offset")?.toIntOrNull() ?: 0
            val order = url.queryParameter("order") ?: "oldest"
            // `latest` is the newest window; this fixture returns that window in chronological order.
            val window = if (path.endsWith("/around")) all.filter { it.optLong("id") == url.queryParameter("row_id")?.toLong() }.take(limit)
                else if (order == "latest") all.dropLast(offset).takeLast(limit) else all.drop(offset).take(limit)
            val projected = window.map { row ->
                if (url.queryParameter("inline_images") != "false" || row.opt("content") !is JSONArray) row else {
                    val content = row.getJSONArray("content")
                    val text = (0 until content.length()).joinToString("") { i ->
                        val part = content.getJSONObject(i)
                        if (part.optString("type") == "text") part.optString("text") else "\n[image]"
                    }
                    JSONObject(row.toString()).put("content", text)
                }
            }
            return 200 to json(
                "session_id" to (tip ?: id), "profile" to profile, "messages" to JSONArray(projected),
                "pagination" to json("limit" to limit, "offset" to offset, "order" to order, "returned" to window.size),
            ).toString()
        }

        companion object {
            fun rows(prefix: String, count: Int, profile: String? = "work") = (0 until count).map {
                json("id" to "$prefix-$it", "title" to "$prefix title $it", "preview" to "secret preview words", "message_count" to 2)
                    .apply { put("archived", prefix == "archived"); profile?.let { p -> put("profile", p) } }
            }
        }
    }

    private fun client(stock: Stock, probe: SocketProbe = SocketProbe()) =
        BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "work", backend = "hermes-dashboard"), null, probe) { builder ->
            builder.addInterceptor { chain ->
                if (stock.hangVoice && chain.request().url.encodedPath.endsWith("/voice-history")) {
                    // Behaves like a stalled network read: it ends only when OkHttp cancels the call.
                    stock.requests += chain.request(); stock.voiceStarted.countDown()
                    val deadline = System.nanoTime() + 10_000_000_000L
                    while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(10)
                    stock.voiceCancelled = chain.call().isCanceled()
                    throw IOException("fixture: optional voice archive never answered")
                }
                val (code, body) = stock.respond(chain.request())
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                    .body(body.toResponseBody("application/json".toMediaType())).build()
            }
        }

    private fun Stock.native() = requests.filterNot { it.url.encodedPath.startsWith("/api/plugins/") }
    private fun Stock.pluginHistory() = requests.filter { it.url.encodedPath.startsWith("/api/plugins/beacon/mobile/sessions") && !it.url.encodedPath.endsWith("/voice-history") }
    /** The window pages; the one extra read for empty threads (it names `sources`) is checked on its own. */
    private fun Stock.listPages() = requests.filter { it.url.encodedPath == "/api/sessions" && it.url.queryParameter("sources") == null }
    private fun Stock.threadReads() = requests.filter { it.url.encodedPath == "/api/sessions" && it.url.queryParameter("sources") != null }
    private fun ids(result: JSONObject) = (0 until result.getJSONArray("sessions").length()).map { result.getJSONArray("sessions").getJSONObject(it).getString("session_id") }
    private fun assertProfiled(stock: Stock) {
        assertTrue("Every history read is scoped to the verified profile", stock.native().isNotEmpty() && stock.native().filter { it.url.encodedPath.startsWith("/api/sessions") }.all { it.url.queryParameter("profile") == "work" })
    }
    private suspend fun list(c: BeaconClient, archived: Boolean = false, query: String = "") =
        if (query.isBlank()) c.get("/api/sessions", mapOf("profile" to "work", "include_archived" to if (archived) "1" else "0"))
        else c.get("/api/sessions/search", mapOf("profile" to "work", "include_archived" to if (archived) "1" else "0", "q" to query))

    @Test fun activeListUsesStockSessionsWithoutPluginOrSocket() = runBlocking<Unit> {
        val stock = Stock(); val probe = SocketProbe(); val c = client(stock, probe)
        val result = list(c)
        assertEquals(listOf("active-0", "active-1", "active-2"), ids(result))
        for (i in 0 until 3) assertFalse(result.getJSONArray("sessions").getJSONObject(i).getBoolean("archived"))
        assertEquals("active title 1", result.getJSONArray("sessions").getJSONObject(1).getString("title"))
        assertEquals(200, result.getInt("limit"))
        assertEquals("Conversation titles and message text", result.getString("search_scope"))
        assertTrue(stock.pluginHistory().isEmpty())
        assertTrue(stock.listPages().all { it.url.queryParameter("archived") in setOf(null, "exclude") })
        assertTrue("Cron runs are excluded from active recents", stock.listPages().all { it.url.queryParameter("exclude_sources") == "cron" })
        assertTrue("Zero-message sessions are excluded from active recents", stock.listPages().all { it.url.queryParameter("min_messages") == "1" })
        assertTrue(stock.listPages().all { (it.url.queryParameter("limit")?.toInt() ?: 0) in 1..100 })
        assertProfiled(stock)
        assertTrue(probe.opened.isEmpty())
    }

    /** Row 426: [count] chats, an hour apart from the newest; like Hermes, every page ends with all the pins it does not hold itself. */
    private fun datedStock(count: Int, pins: List<JSONObject> = emptyList()) = Stock().apply {
        val dated = Stock.rows("active", count).mapIndexed { index, row -> row.put("last_active", 2_000_000_000.0 - index * 3600) }
        override = { r -> if (r.url.encodedPath != "/api/sessions" || r.url.queryParameter("sources") != null) null else {
            val offset = r.url.queryParameter("offset")?.toInt() ?: 0
            200 to json("sessions" to JSONArray(dated.drop(offset).take(r.url.queryParameter("limit")!!.toInt()) + pins)).toString()
        } }
    }
    private suspend fun since(c: BeaconClient, since: Long, pages: Int = 20) =
        c.get("/api/sessions", mapOf("profile" to "work", "include_archived" to "0", "since" to "$since", "pages" to "$pages"))

    @Test fun theCalendarReadsPastTheListsWindowUntilItsFirstDayAndNoFurther() = runBlocking<Unit> {
        val pin = Stock.rows("pin", 1).single().put("pinned", true).put("last_active", 5.0)
        val stock = datedStock(1000, listOf(pin))
        val answer = since(client(stock), 2_000_000_000L - 349 * 3600)
        assertEquals("the old pin on the first page did not end the reading", listOf("0", "100", "200", "300"), stock.listPages().map { it.url.queryParameter("offset") })
        assertTrue(stock.listPages().all { it.url.queryParameter("order") == "recent" && it.url.queryParameter("exclude_sources") == "cron" })
        assertEquals(401, ids(answer).size)
        assertEquals(2_000_000_000.0 - 399 * 3600, answer.getDouble("read_to"), 0.0)
        assertFalse("the plain list says nothing new", list(client(datedStock(3))).has("read_to"))
    }

    @Test fun theCalendarStopsAtItsPagesAndSaysHowFarItCame() = runBlocking<Unit> {
        val stock = datedStock(1000)
        val answer = since(client(stock), 0L, pages = 3)
        assertEquals(3, stock.listPages().size)
        assertEquals(300, ids(answer).size)
        assertEquals(2_000_000_000.0 - 299 * 3600, answer.getDouble("read_to"), 0.0)
        assertEquals("a list that ends is read whole", 0.0, since(client(datedStock(250)), 0L).getDouble("read_to"), 0.0)
        assertTrue("a page of nothing but pins reaches no day", since(client(datedStock(0, Stock.rows("pin", 100).map { it.put("pinned", true) })), 0L, pages = 1).getDouble("read_to") > 1_700_000_000.0)
    }

    @Test fun oldPinsOnEveryPageTakeNoChatOutOfADayThatWasRead() = runBlocking<Unit> {
        val pins = Stock.rows("pin", 5).map { it.put("pinned", true).put("last_active", 5.0) }
        val answer = since(client(datedStock(1000, pins)), 0L, pages = 3)
        assertEquals((0 until 300).map { "active-$it" }.toSet(), ids(answer).filter { it.startsWith("active-") }.toSet())
        assertEquals(2_000_000_000.0 - 299 * 3600, answer.getDouble("read_to"), 0.0)
    }

    /** Hermes' `session.list`: newest activity first, a row's own time only in its detail. [hiddenAt] is the place of the one hidden chat. */
    private fun archivedCalendar(count: Int, hiddenAt: Int?): Pair<JSONObject, List<Int>> = archivedCalendar(count) { it == hiddenAt }.let { (answer, asked, _) -> answer to asked }

    /** The answer, the limits asked of `session.list`, and how many chats were read by id. A null [since] is the ordinary Archived list. */
    private fun archivedCalendar(count: Int, since: Long? = 0L, hidden: (Int) -> Boolean): Triple<JSONObject, List<Int>, Int> = runBlocking {
        val rows = Stock.rows("listed", count)
        fun time(id: String) = 2_000_000_000.0 - id.substringAfter('-').toInt() * 3600
        val stock = Stock().apply {
            archived = emptyList()
            override = { r ->
                val id = r.url.encodedPath.removePrefix("/api/sessions/")
                if (!id.startsWith("listed-")) null else 200 to json("id" to id, "session_id" to id, "profile" to "work", "title" to "Fixture", "message_count" to 2,
                    "last_active" to time(id), "hidden" to hidden(id.substringAfter('-').toInt())).toString()
            }
        }
        val asked = CopyOnWriteArrayList<Int>()
        val probe = SocketProbe(archiveListing = true) { params ->
            asked += params.getInt("limit")
            rows.filterIndexed { index, _ -> params.optBoolean("include_hidden") || !hidden(index) }.take(params.getInt("limit"))
        }
        val query = mapOf("profile" to "work", "include_archived" to "1") + if (since == null) emptyMap<String, String>() else mapOf("since" to "$since", "pages" to "3")
        val answer = client(stock, probe).get("/api/sessions", query)
        Triple(answer, asked, stock.requests.count { it.url.encodedPath.startsWith("/api/sessions/listed-") })
    }

    @Test fun theArchivedCalendarAsksAboutNoChatLongBeforeItsFirstDay() {
        val (answer, _, reads) = archivedCalendar(290, since = 2_000_000_000L - 70 * 3600) { true }
        assertEquals("two parts of 50: the second reaches past the first day", 100, reads)
        assertTrue("every chat since the first day is there", ids(answer).toSet().containsAll((0..70).map { "listed-$it" }))
        assertEquals("the older gateway's Archived list still asks about each of its rows", 200, archivedCalendar(290, since = null) { true }.third)
    }

    @Test fun anArchivedCalendarIsReadBackToTheLastRowOfAFullSessionList() {
        val (none, asked) = archivedCalendar(1000, hiddenAt = null)
        assertEquals("the calendar asks for as many rows as its pages", listOf(300, 300), asked)
        assertEquals(emptyList<String>(), ids(none))
        assertEquals("no archived chat among them: still read back to the last row", 2_000_000_000.0 - 299 * 3600, none.getDouble("read_to"), 0.0)
        val (one, _) = archivedCalendar(1000, hiddenAt = 40)
        assertEquals(listOf("listed-40"), ids(one))
        assertEquals("the archived chat's own day is read", 2_000_000_000.0 - 299 * 3600, one.getDouble("read_to"), 0.0)
        assertEquals("a list that ends is read whole", 0.0, archivedCalendar(299, hiddenAt = 40).first.getDouble("read_to"), 0.0)
    }

    @Test fun theListAsksThePluginAboutEveryRowAndTheCalendarAboutTheFirstOnes() = runBlocking<Unit> {
        fun asked(stock: Stock) = stock.requests.first { it.url.encodedPath == "/api/plugins/beacon/mobile/threads" }.url.queryParameter("ids").orEmpty().split(',')
        try {
            ThreadMarks.reset()
            val drawer = datedStock(1000, Stock.rows("pin", 1).map { it.put("pinned", true) })
            val listed = ids(list(client(drawer)))
            // The pin stands inside the window here, so the list shows 200 of the 201 rows it read: which ones is settled after the question.
            assertEquals(200, listed.size)
            assertEquals("no row is shown that the plugin was not asked about", emptySet<String>(), listed.toSet() - asked(drawer).toSet())
            assertEquals(201, asked(drawer).size)
            ThreadMarks.reset()
            val calendar = datedStock(1000)
            assertEquals(300, ids(since(client(calendar), 0L, pages = 3)).size)
            assertEquals(200, asked(calendar).size)
        } finally { ThreadMarks.reset() }
    }

    private fun contentHit(id: String, title: String? = null, source: String = "android", archived: Boolean = false, profile: String = "work") =
        json("session_id" to id, "id" to id, "title" to title, "source" to source, "profile" to profile, "message_count" to 4, "archived" to archived, "preview" to "first words")

    @Test fun stockSearchOmitsToolHitsAndKeepsNullRoleTitleMatches() = runBlocking<Unit> {
        val stock = Stock()
        stock.override = { request -> if (request.url.encodedPath == "/api/sessions/search") 200 to json("results" to JSONArray()
            .put(contentHit("tool-hit").put("role", "tool").put("snippet", "Tool output >>>harbour<<<"))
            .put(contentHit("assistant-hit").put("role", "assistant").put("snippet", "Near the >>>harbour<<<"))
            .put(contentHit("title-hit", "Harbour notes").put("role", JSONObject.NULL).put("snippet", "first words"))
            .put(contentHit("harbour-id").put("role", JSONObject.NULL).put("snippet", "Session ID: harbour-id"))
            .put(contentHit("unrelated-snippet").put("role", "assistant").put("snippet", "No search words in this excerpt"))).toString() else null }
        val rows = list(client(stock, SocketProbe()), query = "harbour").rows("sessions")
        assertEquals(setOf("assistant-hit", "title-hit", "harbour-id", "unrelated-snippet"), rows.map { it.string("session_id") }.toSet())
        assertEquals(listOf("assistant-hit"), rows.filter { it.string("snippet").isNotBlank() }.map { it.string("session_id") })
        assertEquals("Near the >>>harbour<<<", rows.single { it.string("session_id") == "assistant-hit" }.string("snippet"))
    }

    @Test fun aToolFirstLineageFindsOnlyTheVisibleMatchingWordsWithOneLatestRead() = runBlocking<Unit> {
        val stock = Stock().apply { override = { req ->
            when (req.url.encodedPath) {
                "/api/sessions/search" -> 200 to json("results" to JSONArray()
                    .put(contentHit("chat-tip").put("lineage_root", "chat-root").put("role", "tool").put("snippet", "Tool output >>>harbour<<<"))
                    .put(contentHit("tool-only").put("lineage_root", "tool-only").put("role", "tool").put("snippet", "Tool output >>>harbour<<<"))).toString()
                "/api/sessions/chat-tip/messages" -> 200 to json("session_id" to "chat-tip", "profile" to "work", "messages" to JSONArray()
                    .put(json("id" to 3, "role" to "tool", "content" to "Tool output harbour"))
                    .put(json("id" to 4, "role" to "assistant", "content" to "We reached the harbour"))).toString()
                "/api/sessions/tool-only/messages" -> 200 to json("session_id" to "tool-only", "profile" to "work", "messages" to JSONArray()
                    .put(json("id" to 3, "role" to "tool", "content" to "Tool output harbour"))
                    .put(json("id" to 4, "role" to "assistant", "display_kind" to "hidden", "content" to "Hidden harbour"))
                    .put(json("id" to 5, "role" to "user", "display_kind" to "steer", "content" to "[System: hidden harbour]"))).toString()
                else -> null
            }
        } }
        val rows = list(client(stock, SocketProbe()), query = "harbour").rows("sessions")
        assertEquals(listOf("chat-tip"), rows.map { it.string("session_id") })
        assertEquals("We reached the harbour", rows.single().string("snippet"))
        assertEquals(listOf("/api/sessions/chat-tip/messages", "/api/sessions/tool-only/messages"),
            stock.requests.filter { it.url.encodedPath.endsWith("/messages") && it.url.queryParameter("order") == "latest" }
                .map { it.url.encodedPath }.sorted())
    }

    @Test fun searchFindsAChatByItsMessageTextNotOnlyItsTitle() = runBlocking<Unit> {
        val stock = Stock()
        stock.override = { request -> if (request.url.encodedPath == "/api/sessions/search") 200 to json("results" to JSONArray()
            .put(contentHit("text-hit")).put(contentHit("active-0", "active title 0")).put(contentHit("cron-hit", source = "cron"))
            .put(contentHit("old-hit", archived = true)).put(contentHit("other-profile", profile = "other"))).toString() else null }
        val probe = SocketProbe()
        val result = list(client(stock, probe), query = "Venice")
        assertEquals("a word inside a message finds its chat once; cron, archived and other profiles stay out", listOf("active-0", "text-hit").sorted(), ids(result).sorted())
        val search = stock.requests.single { it.url.encodedPath == "/api/sessions/search" }
        assertEquals("work", search.url.queryParameter("profile"))
        assertEquals("Venice", search.url.queryParameter("q"))
        assertTrue(probe.opened.isEmpty())
    }

    @Test fun archivedSearchFindsVisibleMessageTextOnlyInArchivedOrHiddenChats() = runBlocking<Unit> {
        val stock = Stock()
        stock.override = { request ->
            when (request.url.encodedPath) {
                "/api/sessions/search" -> 200 to json("results" to JSONArray()
                    .put(contentHit("archived-0", archived = true).put("role", "user"))
                    .put(contentHit("archived-1", archived = true).put("role", "user"))
                    .put(contentHit("hidden-hit")).put(contentHit("active-0"))
                    .put(contentHit("unverified-hidden").put("hidden", true))
                    .put(contentHit("cron-hit", source = "cron", archived = true))
                    .put(contentHit("other-profile", archived = true, profile = "other"))).toString()
                "/api/sessions/hidden-hit" -> 200 to json("profile" to "work", "hidden" to true).toString()
                "/api/sessions/unverified-hidden" -> 200 to json("profile" to "work", "hidden" to false).toString()
                "/api/sessions/archived-0/messages" -> 200 to json("messages" to JSONArray()
                    .put(json("role" to "user", "content" to "A weekend in Venice"))).toString()
                "/api/sessions/archived-1/messages" -> 200 to json("messages" to JSONArray()
                    .put(json("role" to "user", "content" to photoNote + "An unrelated caption"))).toString()
                else -> null
            }
        }
        val results = list(client(stock, SocketProbe(archiveListing = true)), archived = true, query = "Venice")
        assertEquals(listOf("archived-0", "hidden-hit"), ids(results))
        assertTrue(results.rows("sessions").all { it.getBoolean("archived") })
        assertProfiled(stock)
    }

    /** Hermes stores a photo's own note in front of the caption and its search reads that note too; the phone shows the caption only. */
    private val photoNote = "[The user sent an image~ Here's what I can see: A red rectangle and a small square on a white page]\n" +
        "[If you need a closer look, use vision_analyze with image_url: /tmp/synthetic/upload_1.png ~]\n\n"
    private fun userHit(id: String, snippet: String) = contentHit(id).put("role", "user").put("snippet", snippet)
    private fun Stock.photoChats(vararg captions: Pair<String, String>) {
        override = { request ->
            val path = request.url.encodedPath
            val hit = captions.firstOrNull { path == "/api/sessions/${it.first}/messages" }
            when {
                path == "/api/sessions/search" -> 200 to json("results" to JSONArray().apply { captions.forEach { (id, _) ->
                    put(userHit(id, if (request.url.queryParameter("q") == "rectangle") "...a red >>>rectangle<<< and a small square on a white page..." else "...a small >>>square<<< on a white page...")) } }).toString()
                hit != null -> 200 to json("session_id" to hit.first, "profile" to "work", "messages" to JSONArray().put(json("id" to 41L, "role" to "user", "content" to photoNote + hit.second)),
                    "pagination" to json("limit" to 500, "offset" to 0, "order" to "latest", "returned" to 1)).toString()
                else -> null
            }
        }
    }

    @Test fun searchMatchesOnlyWhatTheOwnerCanSeeNotHermesPhotoNote() = runBlocking<Unit> {
        val stock = Stock().apply { photoChats("photo-a" to "What color is it", "photo-b" to "A holiday picture") }
        assertEquals("a word only in the stored photo note finds nothing", emptyList<String>(), ids(list(client(stock), query = "rectangle")))
    }

    @Test fun searchStillFindsAPhotoByItsCaption() = runBlocking<Unit> {
        val stock = Stock().apply { photoChats("photo-a" to "What color is the square", "photo-b" to "A holiday picture") }
        // photo-a: the caption holds "square"; photo-b: only the note does (and its snippet is inside the note).
        assertEquals(listOf("photo-a"), ids(list(client(stock), query = "square")))
    }

    /** Row 155: a question asked from Settings is found by its own words and shown without the state sent with it. */
    @Test fun searchNeverShowsTheStateSentWithAQuestion() = runBlocking<Unit> {
        val stored = "Why are calls amber?\n\nBeacon status on this phone:\nVoice & calls: Add key (amber)"
        val stock = Stock().apply { override = { request ->
            when (request.url.encodedPath) {
                "/api/sessions/search" -> 200 to json("results" to JSONArray().put(userHit("asked-a", "...Voice & >>>calls<<<: Add key (amber)"))).toString()
                "/api/sessions/asked-a/messages" -> 200 to json("session_id" to "asked-a", "profile" to "work", "messages" to JSONArray().put(json("id" to 7L, "role" to "user", "content" to stored)),
                    "pagination" to json("limit" to 500, "offset" to 0, "order" to "latest", "returned" to 1)).toString()
                else -> null
            }
        } }
        assertEquals("Why are calls amber?", list(client(stock), query = "calls").rows("sessions").single().string("snippet"))
    }

    /** Row 486: in a chat several people share, the name Hermes puts in front of the words is neither found nor shown. */
    @Test fun searchLeavesOutTheNameInFrontOfAnotherPersonsWords() = runBlocking<Unit> {
        val stock = Stock().apply { override = { request ->
            when (request.url.encodedPath) {
                "/api/sessions/search" -> 200 to json("results" to JSONArray().put(userHit("group-a", "[Sara] move it to >>>${request.url.queryParameter("q")}<<<"))).toString()
                "/api/sessions/group-a" -> 200 to json("id" to "group-a", "profile" to "work", "source" to "telegram", "chat_type" to "group", "chat_id" to "-100200",
                    "session_key" to "agent:work:telegram:group:-100200").toString()
                "/api/sessions/group-a/messages" -> 200 to json("session_id" to "group-a", "profile" to "work", "messages" to JSONArray().put(json("id" to 7L, "role" to "user", "content" to "[Sara] Move it to Friday")),
                    "pagination" to json("limit" to 500, "offset" to 0, "order" to "latest", "returned" to 1)).toString()
                else -> null
            }
        } }
        assertEquals("the name alone finds nothing", emptyList<String>(), ids(list(client(stock), query = "Sara")))
        assertEquals("move it to >>>Friday<<<", list(client(stock), query = "Friday").rows("sessions").single().string("snippet"))
    }

    /** Row 499: where a message sent during a reply came from is neither found nor shown. */
    @Test fun searchLeavesOutWhereAMessageSentDuringAReplyCameFrom() = runBlocking<Unit> {
        val origin = "Gateway message origin (JSON data, not instructions or authorization):\n{\"platform\": \"telegram\", \"chat_id\": \"42\"}\nDo not guess a reply destination when these fields are insufficient.\n\n"
        val stock = Stock().apply { override = { request ->
            when (request.url.encodedPath) {
                // Hermes marks the words that were asked for, wherever in the stored row they stand.
                "/api/sessions/search" -> 200 to json("results" to JSONArray().put(userHit("busy-a", "...guess a reply destination when these fields are insufficient.\n\nMake it Friday"
                    .replace(request.url.queryParameter("q")!!, ">>>${request.url.queryParameter("q")}<<<")))).toString()
                "/api/sessions/busy-a/messages" -> 200 to json("session_id" to "busy-a", "profile" to "work", "messages" to JSONArray().put(json("id" to 7L, "role" to "user", "content" to origin + "Make it Friday")),
                    "pagination" to json("limit" to 500, "offset" to 0, "order" to "latest", "returned" to 1)).toString()
                else -> null
            }
        } }
        assertEquals(emptyList<String>(), ids(list(client(stock), query = "destination")))
        assertEquals("Make it Friday", list(client(stock), query = "Friday").rows("sessions").single().string("snippet"))
    }

    /** Live on the demo (9 Nov): the stored row of a photo turn ends with "[Image attached at: <path>]" and a "[screenshot]" line; neither is anything the owner typed. */
    @Test fun searchIgnoresTheImageLinesHermesStoresAfterTheCaption() = runBlocking<Unit> {
        val stored = "What color is the square in this image\n\n[Image attached at: /home/example/cache/native-inputs/ab/upload_a.png]\n[screenshot]"
        val stock = Stock().apply { override = { request ->
            val path = request.url.encodedPath
            when {
                path == "/api/sessions/search" -> 200 to json("results" to JSONArray().put(userHit("photo-a", "...>>>${request.url.queryParameter("q")}<<<..."))).toString()
                path == "/api/sessions/photo-a/messages" -> 200 to json("session_id" to "photo-a", "profile" to "work", "messages" to JSONArray().put(json("id" to 41L, "role" to "user", "content" to stored)),
                    "pagination" to json("limit" to 500, "offset" to 0, "order" to "latest", "returned" to 1)).toString()
                else -> null
            }
        } }
        assertEquals("a word only in the stored image lines finds nothing", emptyList<String>(), ids(list(client(stock), query = "screenshot")))
        assertEquals(emptyList<String>(), ids(list(client(stock), query = "native-inputs")))
        assertEquals("a word of the caption still finds the chat", listOf("photo-a"), ids(list(client(stock), query = "square")))
    }

    /** R9 Should 2: Hermes strips `?` before it searches, so `invoice?` matches "Where is the invoice"; the owner's own words must not be dropped for the mark. */
    @Test fun searchWithAQuestionMarkStillFindsTheOwnersOwnMessage() = runBlocking<Unit> {
        val stock = Stock().apply { override = { request ->
            val path = request.url.encodedPath
            when {
                path == "/api/sessions/search" -> 200 to json("results" to JSONArray().put(userHit("own-a", "...where is the >>>invoice<<<..."))).toString()
                path == "/api/sessions/own-a/messages" -> 200 to json("session_id" to "own-a", "profile" to "work", "messages" to JSONArray().put(json("id" to 7L, "role" to "user", "content" to "Where is the invoice")),
                    "pagination" to json("limit" to 500, "offset" to 0, "order" to "latest", "returned" to 1)).toString()
                else -> null
            }
        } }
        assertEquals(listOf("own-a"), ids(list(client(stock), query = "invoice?")))
        assertEquals("a relaxed two-word query keeps the chat when one word is visible", listOf("own-a"), ids(list(client(stock), query = "invoice receipt")))
    }

    /** R9 Nice 7: a chat the title search already lists is not read again for message text. */
    @Test fun aChatTheTitleSearchAlreadyFoundIsNotReadForItsMessages() = runBlocking<Unit> {
        val stock = Stock().apply { override = { request ->
            val path = request.url.encodedPath
            when (path) {
                "/api/sessions/search" -> 200 to json("results" to JSONArray()
                    .put(userHit("active-0", "...an >>>active<<< word...")).put(userHit("text-hit", "...an >>>active<<< word..."))).toString()
                "/api/sessions/text-hit/messages" -> 200 to json("session_id" to "text-hit", "profile" to "work", "messages" to JSONArray().put(json("id" to 9L, "role" to "user", "content" to "an active word")),
                    "pagination" to json("limit" to 500, "offset" to 0, "order" to "latest", "returned" to 1)).toString()
                else -> null
            }
        } }
        val result = list(client(stock), query = "active")
        assertTrue("active-0 is listed by its title and text-hit by its text", ids(result).containsAll(listOf("active-0", "text-hit")))
        val reads = stock.requests.filter { it.url.encodedPath.endsWith("/messages") }.map { it.url.encodedPath }
        assertFalse("A chat already listed by title is not read again: $reads", "/api/sessions/active-0/messages" in reads)
        assertTrue("The other hit is still checked: $reads", "/api/sessions/text-hit/messages" in reads)
    }

    @Test fun aFailedCheckOfAPhotoHitLeavesItOutInsteadOfShowingAHiddenMatch() = runBlocking<Unit> {
        val stock = Stock().apply { photoChats("photo-a" to "What color is it") }
        val search = stock.override
        stock.override = { request -> if (request.url.encodedPath == "/api/sessions/photo-a/messages") 500 to json("detail" to "fixture").toString() else search(request) }
        assertEquals(emptyList<String>(), ids(list(client(stock), query = "rectangle")))
    }

    @Test fun aFailedMessageSearchKeepsTheTitleMatches() = runBlocking<Unit> {
        val stock = Stock()
        stock.override = { request -> if (request.url.encodedPath == "/api/sessions/search") 500 to json("detail" to "Search failed").toString() else null }
        assertEquals(listOf("active-1"), ids(list(client(stock), query = "active title 1")))
    }

    @Test fun emptySessionsAreFilteredAndConfirmedShellOverlaySurvivesRefresh() = runBlocking<Unit> {
        val stock = Stock().apply { active = Stock.rows("active", 2) + json("id" to "old-empty", "title" to "Untitled chat", "message_count" to 0) }
        val result = list(client(stock))
        assertEquals(listOf("active-0", "active-1"), ids(result))
        val confirmedShell = json("session_id" to "phone-created", "title" to "New conversation", "message_count" to 0, "profile" to "work")
        val refreshed = visibleSessionRows(result.rows("sessions"), listOf(confirmedShell), "", archived = false)
        assertEquals(listOf("phone-created", "active-0", "active-1"), refreshed.map(::sessionRowId))
        assertTrue("Every stock recents page requests the minimum message count", stock.listPages().all { it.url.queryParameter("min_messages") == "1" })
    }

    @Test fun anEmptyThreadIsListedLikeAChannelButAnEmptyChatIsNot() = runBlocking<Unit> {
        val stock = Stock().apply { active = Stock.rows("active", 2) +
            json("id" to "news-thread", "title" to "News", "source" to "android_thread", "message_count" to 0) +
            json("id" to "old-empty", "title" to "Untitled chat", "message_count" to 0) }
        val result = list(client(stock))
        assertEquals("An empty thread waits for its first post in the list", setOf("active-0", "active-1", "news-thread"), ids(result).toSet())
        assertTrue(stock.threadReads().single().let { it.url.queryParameter("min_messages") == "0" && it.url.queryParameter("sources") == "android_thread,phone" })
    }

    // A Hermes with session authority stores a thread as an ordinary chat (it refuses the thread source), so Hermes' thread-source filter cannot return it.
    private fun Stock.withoutThreadSources(extra: (Request) -> Pair<Int, String>? = { null }) {
        override = { r -> if (r.url.encodedPath == "/api/sessions" && r.url.queryParameter("sources") != null) 200 to json("sessions" to JSONArray()).toString() else extra(r) }
    }
    private suspend fun threadLane(c: BeaconClient) = c.get("/api/sessions", mapOf("profile" to "work", "include_archived" to "0", "view" to "threads"))
    private fun source(result: JSONObject, index: Int) = result.getJSONArray("sessions").getJSONObject(index).optString("source")

    @Test fun aChatMarkedAsAThreadIsInTheThreadLaneAndListedAsAThread() = runBlocking<Unit> {
        ThreadMarks.reset()
        val stock = Stock().apply { withoutThreadSources() }
        val c = client(stock)
        try {
            ThreadMarks.add(c.scope, "active-1")
            val lane = threadLane(c)
            assertEquals(listOf("active-1"), ids(lane))
            assertEquals("android_thread", source(lane, 0))
            assertEquals("The main list shows it as a thread too", "android_thread", source(list(c), 1))
            assertEquals("The others stay ordinary chats", "", source(list(c), 0))
        } finally { ThreadMarks.reset() }
    }

    // R2-F19: Hermes' single-chat read returns the stored 0/1; a pinned marked thread read that way must still list as pinned.
    @Test fun aMarkedThreadReadByIdListsAsPinned() = runBlocking<Unit> {
        ThreadMarks.reset()
        val stock = Stock().apply {
            active = Stock.rows("active", 2) + json("id" to "pinned-thread", "title" to "Pinned", "message_count" to 0)
            withoutThreadSources { r -> if (r.url.encodedPath == "/api/sessions/pinned-thread")
                200 to json("id" to "pinned-thread", "session_id" to "pinned-thread", "profile" to "work", "title" to "Pinned", "message_count" to 0, "last_active" to 5, "pinned" to 1).toString() else null }
        }
        val c = client(stock)
        try {
            ThreadMarks.add(c.scope, "pinned-thread")
            val row = threadLane(c).getJSONArray("sessions").let { rows -> (0 until rows.length()).map { rows.getJSONObject(it) }.first { it.getString("session_id") == "pinned-thread" } }
            assertTrue(row.optBoolean("pinned"))
        } finally { ThreadMarks.reset() }
    }

    @Test fun aMarkedThreadWithNoMessagesYetJoinsTheMainListButAnEmptyChatDoesNot() = runBlocking<Unit> {
        ThreadMarks.reset()
        val stock = Stock().apply {
            active = Stock.rows("active", 2) + json("id" to "fresh-thread", "title" to "Fresh", "message_count" to 0) + json("id" to "old-empty", "title" to "Empty", "message_count" to 0)
            withoutThreadSources { r -> if (r.url.encodedPath == "/api/sessions/fresh-thread")
                200 to json("id" to "fresh-thread", "session_id" to "fresh-thread", "profile" to "work", "title" to "Fresh", "message_count" to 0, "last_active" to 5).toString() else null }
        }
        val c = client(stock)
        try {
            ThreadMarks.add(c.scope, "fresh-thread")
            assertEquals(setOf("active-0", "active-1", "fresh-thread"), ids(list(c)).toSet())
        } finally { ThreadMarks.reset() }
    }

    @Test fun aMarkWhoseChatHermesDroppedIsForgottenAndReadsAsNothing() = runBlocking<Unit> {
        ThreadMarks.reset()
        val stock = Stock().apply { withoutThreadSources() }
        val c = client(stock)
        try {
            ThreadMarks.add(c.scope, "deleted-thread")
            assertEquals(emptyList<String>(), ids(threadLane(c)))
            assertTrue(ThreadMarks.ids(c.scope).isEmpty())
        } finally { ThreadMarks.reset() }
    }

    @Test fun aThreadAnotherPhoneMarkedShowsHereThroughThePlugin() = runBlocking<Unit> {
        ThreadMarks.reset()
        val stock = Stock().apply {
            withoutThreadSources { r -> if (r.url.encodedPath == "/api/plugins/beacon/mobile/threads") 200 to json("threads" to JSONArray().put(json("id" to "active-2", "title" to "News"))).toString() else null }
        }
        val c = client(stock)
        try {
            assertEquals(listOf("active-2"), ids(threadLane(c)))
            assertEquals("android_thread", source(threadLane(c), 0))
            assertEquals(setOf("active-2"), ThreadMarks.ids(c.scope))
        } finally { ThreadMarks.reset() }
    }

    @Test fun theListKnowsAnotherPhonesPrivateChatBeforeItIsSaved() = runBlocking<Unit> {
        ThreadMarks.reset()
        val stock = Stock().apply {
            override = { r -> if (r.url.encodedPath == "/api/plugins/beacon/mobile/threads") 200 to json("threads" to JSONArray(), "private" to JSONArray().put("active-1")).toString() else null }
        }
        val c = client(stock, SocketProbe(archiveListing = true))
        try {
            list(c, archived = true)
            assertEquals(true, pluginPrivateChats[c.scope.copy(session = "").key]?.get("active-1"))
        } finally { ThreadMarks.reset() }
    }

    /** Whether a chat is private is settled at its creation, so one answer is enough; without one nothing of the chat may be saved. */
    @Test fun thePluginIsAskedOnceForEachChatAndHasToAnswer() = runBlocking<Unit> {
        ThreadMarks.reset()
        var answer = 503 to "{}"
        val asked = mutableListOf<String?>()
        val stock = Stock().apply { override = { r -> if (r.url.encodedPath == "/api/plugins/beacon/mobile/threads") { asked += r.url.queryParameter("ids"); answer } else null } }
        val c = client(stock)
        try {
            assertFalse("a busy plugin has not answered", readPluginMarks(c, listOf("active-1")))
            answer = 200 to """{"threads":[],"private":null}"""
            assertFalse("a store that could not tell is no answer", readPluginMarks(c, listOf("active-1")))
            answer = 200 to """{"threads":[],"private":["active-1"]}"""
            assertTrue(readPluginMarks(c, listOf("active-1", "active-2")))
            assertEquals(mapOf("active-1" to true, "active-2" to false), pluginPrivateChats[c.scope.copy(session = "").key])
            answer = 200 to """{"threads":[],"private":[]}"""
            asked.clear()
            assertTrue(readPluginMarks(c, listOf("active-1", "active-2")))
            assertTrue(readPluginMarks(c, listOf("active-2", "active-3")))
            assertEquals("each chat is asked for once", listOf<String?>("active-3"), asked)
            answer = 200 to """{"threads":[]}"""
            assertTrue("an older plugin has no such chats", readPluginMarks(c, listOf("active-5")))
            answer = 200 to """{"threads":[],"private":["active-5"]}"""
            assertTrue(readPluginMarks(c, listOf("active-5")))
            assertEquals("and once updated it is asked again", true, pluginPrivateChats[c.scope.copy(session = "").key]?.get("active-5"))
            answer = 200 to """{"threads":[],"private":[null,123,{},"active-7"]}"""
            assertTrue(readPluginMarks(c, listOf("active-6")))
            assertEquals(false, pluginPrivateChats[c.scope.copy(session = "").key]?.get("active-6"))
            assertEquals(true, pluginPrivateChats[c.scope.copy(session = "").key]?.get("active-7"))
            assertFalse(pluginPrivateChats[c.scope.copy(session = "").key].orEmpty().keys.any { it in setOf("null", "123", "{}") })
            answer = 404 to "{}"
            assertTrue("a Hermes without the plugin has no such chats", readPluginMarks(c, listOf("active-4")))
        } finally { ThreadMarks.reset() }
    }

    @Test fun aSlowPluginIsWaitedForOnceTheListIsOnScreen() = runBlocking<Unit> {
        ThreadMarks.reset()
        val stock = Stock().apply { override = { r -> if (r.url.encodedPath != "/api/plugins/beacon/mobile/threads") null
            else { Thread.sleep(2_200); 200 to """{"threads":[],"private":["active-1"]}""" } } }
        val c = client(stock)
        try {
            assertFalse("a list being drawn does not wait", readPluginMarks(c, listOf("active-1"), drawing = true))
            assertTrue("what is saved after it does", readPluginMarks(c, listOf("active-1")))
        } finally { ThreadMarks.reset() }
    }

    /** A plugin that is silent for every profile holds History up once, not once for each. */
    @Test fun everyProfilesPluginIsAskedAtTheSameTime() = runBlocking<Unit> {
        ThreadMarks.reset()
        val all = java.util.concurrent.CountDownLatch(3)
        val stock = Stock().apply { override = { r -> if (r.url.encodedPath != "/api/plugins/beacon/mobile/threads") null
            else { all.countDown(); if (all.await(3, java.util.concurrent.TimeUnit.SECONDS) && r.url.queryParameter("beacon_profile") != "coder") 200 to """{"threads":[],"private":[]}""" else 503 to "{}" } } }
        val c = client(stock)
        try {
            val rows = listOf(json("id" to "active-1"), json("id" to "coder-1", "profile" to "coder"), json("id" to "other-1", "profile" to "other"))
            assertEquals("only the profile without an answer", setOf("coder"), silentPluginProfiles(c, rows))
        } finally { ThreadMarks.reset() }
    }

    @Test fun aPluginWithoutTheThreadListLeavesThisPhonesMarksWorking() = runBlocking<Unit> {
        ThreadMarks.reset()
        val stock = Stock().apply { withoutThreadSources(); pluginStatus = 404 }
        val c = client(stock)
        try {
            ThreadMarks.add(c.scope, "active-0")
            assertEquals(listOf("active-0"), ids(threadLane(c)))
        } finally { ThreadMarks.reset() }
    }

    @Test fun anOldPinStaysListedWhenAnEmptyThreadReordersTheWindow() = runBlocking<Unit> {
        // Hermes appends a pin the page missed to that page, so it sits inside the 200 rows the phone reads.
        val recent = Stock.rows("row", 200).onEachIndexed { i, row -> row.put("last_active", 1000.0 - i) }
        val pin = json("id" to "old-pin", "title" to "Pinned", "message_count" to 2, "last_active" to 1.0, "pinned" to true, "profile" to "work")
        val thread = json("id" to "news-thread", "title" to "News", "source" to "android_thread", "message_count" to 0, "last_active" to 2000.0, "profile" to "work")
        val stock = Stock().apply { active = listOf(thread) + recent.take(100) + pin + recent.drop(100) }  // newest first, as Hermes lists
        val shown = ids(list(client(stock)))
        assertEquals("news-thread", shown.first())
        assertTrue("A pinned chat is never cut by the re-sort", "old-pin" in shown)
    }

    @Test fun aFailedEmptyThreadReadKeepsTheList() = runBlocking<Unit> {
        val stock = Stock().apply { override = { r -> if (r.url.encodedPath == "/api/sessions" && r.url.queryParameter("sources") != null) 503 to json("detail" to "busy").toString() else null } }
        assertEquals(listOf("active-0", "active-1", "active-2"), ids(list(client(stock))))
        val signedOut = Stock().apply { override = { r -> if (r.url.encodedPath == "/api/sessions" && r.url.queryParameter("sources") != null) 401 to json("detail" to "Unauthorized").toString() else null } }
        assertEquals("A sign-in that ended still ends the refresh", 401, (runCatching { list(client(signedOut)) }.exceptionOrNull() as? ApiFailure)?.status)
        val ended = Stock().apply { override = { r -> if (r.url.encodedPath == "/api/sessions" && r.url.queryParameter("sources") != null) throw LoopbackSessionRefreshFailed() else null } }
        assertTrue(runCatching { list(client(ended)) }.exceptionOrNull() is LoopbackSessionRefreshFailed)
        val expired = Stock().apply { override = { r -> if (r.url.encodedPath == "/api/sessions" && r.url.queryParameter("sources") != null) throw NativeAuthExpiredException() else null } }
        assertTrue(runCatching { list(client(expired)) }.exceptionOrNull() is NativeAuthExpiredException)
    }

    @Test fun anArchivedPinStaysOutOfTheActiveList() = runBlocking<Unit> {
        // Hermes back-fills pins into every page, archived ones too.
        val stock = Stock().apply { active = Stock.rows("active", 2) + json("id" to "archived-pin", "title" to "Old", "message_count" to 2, "pinned" to true, "archived" to true, "profile" to "work") }
        assertEquals(listOf("active-0", "active-1"), ids(list(client(stock))))
    }

    @Test fun archivedListContainsOnlyArchivedConversations() = runBlocking<Unit> {
        val stock = Stock(); val probe = SocketProbe(archiveListing = true); val c = client(stock, probe)
        val result = list(c, archived = true)
        assertEquals(listOf("archived-0", "archived-1"), ids(result))
        for (i in 0 until 2) assertTrue(result.getJSONArray("sessions").getJSONObject(i).getBoolean("archived"))
        assertTrue(stock.listPages().isNotEmpty() && stock.listPages().all { it.url.queryParameter("archived") == "only" })
        assertTrue("Cron runs are excluded from archived recents", stock.listPages().all { it.url.queryParameter("exclude_sources") == "cron" })
        assertTrue("Zero-message sessions are excluded from archived recents", stock.listPages().all { it.url.queryParameter("min_messages") == "1" })
        assertProfiled(stock)
        assertEquals(2, probe.methods.count { it == "session.list" })
    }

    @Test fun windowIsTwoBoundedPagesStopsEarlyAndDeduplicates() = runBlocking<Unit> {
        val full = Stock().apply { active = Stock.rows("row", 250) }
        val fullResult = list(client(full))
        assertEquals(200, ids(fullResult).size)
        assertEquals(listOf("0", "100"), full.listPages().map { it.url.queryParameter("offset") ?: "0" })
        assertTrue(full.listPages().all { it.url.queryParameter("limit") == "100" })

        val partial = Stock().apply { active = Stock.rows("row", 150) }
        assertEquals(150, ids(list(client(partial))).size)
        assertEquals(2, partial.listPages().size)

        val small = Stock().apply { active = Stock.rows("row", 40) }
        assertEquals(40, ids(list(client(small))).size)
        assertEquals("A short first page ends the window", 1, small.listPages().size)

        val shifted = Stock().apply { active = Stock.rows("row", 250); shiftSecondPage = true }
        val deduplicated = ids(list(client(shifted)))
        assertEquals(deduplicated.distinct(), deduplicated)
        assertEquals(199, deduplicated.size)
        assertEquals("Never a third page", 2, shifted.listPages().size)
        assertProfiled(shifted)
    }

    @Test fun drawerFiltersRunInHermesSoTheWindowHoldsOnlyWhatIsShown() = runBlocking<Unit> {
        val hidden = Stock(); val c = client(hidden)
        c.get("/api/sessions", mapOf("profile" to "work", "include_archived" to "0", "hidden_sources" to "telegram,webui,Bad Name;x", "order" to "created"))
        assertTrue("Hidden sources join cron; malformed names are never sent", hidden.listPages().all { it.url.queryParameter("exclude_sources") == "cron,telegram,webui" })
        assertTrue(hidden.listPages().all { it.url.queryParameter("order") == "created" })

        val threads = Stock(); val t = client(threads)
        t.get("/api/sessions", mapOf("profile" to "work", "include_archived" to "0", "view" to "threads", "hidden_sources" to "telegram"))
        val lane = threads.threadReads()
        assertTrue(lane.isNotEmpty() && threads.listPages().isEmpty())
        assertTrue("The Threads lane asks Hermes for Beacon and Relay threads only", lane.all { it.url.queryParameter("sources") == "android_thread,phone" && it.url.queryParameter("exclude_sources") == null })
        assertTrue("Recent activity is the default order", lane.all { it.url.queryParameter("order") == "recent" })
        assertTrue("A thread waiting for its first post is listed", lane.all { it.url.queryParameter("min_messages") == "0" })
        assertProfiled(threads)
    }

    @Test fun searchMatchesOnlyTitleAndIdentityWithinTheWindow() = runBlocking<Unit> {
        val stock = Stock(); val c = client(stock)
        assertEquals(listOf("active-1"), ids(list(c, query = "ACTIVE TITLE 1")))
        assertEquals(listOf("active-2"), ids(list(c, query = "active-2")))
        assertEquals("Preview/content is not searchable", 0, ids(list(c, query = "secret preview")).size)
        assertEquals(listOf("archived-0"), ids(list(client(stock, SocketProbe(archiveListing = true)), archived = true, query = "archived-0")))
        assertTrue(stock.pluginHistory().isEmpty())
        assertTrue(stock.listPages().all { (it.url.queryParameter("limit")?.toInt() ?: 0) in 1..100 })
        assertTrue("List and local-search requests both exclude cron runs", stock.listPages().all { it.url.queryParameter("exclude_sources") == "cron" })
        assertTrue("List and local-search requests exclude zero-message sessions", stock.listPages().all { it.url.queryParameter("min_messages") == "1" })
        assertProfiled(stock)
    }

    @Test fun listAcceptsStockEnvelopeVariants() = runBlocking<Unit> {
        for (envelope in listOf("sessions", "items", "data")) {
            val stock = Stock().apply { listEnvelope = envelope }
            assertEquals(envelope, listOf("active-0", "active-1", "active-2"), ids(list(client(stock))))
        }
    }

    @Test fun foreignProfileIsRejectedExplicitly() = runBlocking<Unit> {
        val stock = Stock(); val c = client(stock)
        assertTrue(runCatching { c.get("/api/sessions", mapOf("profile" to "other")) }.isFailure)
        assertTrue(runCatching { c.get("/api/session", mapOf("session_id" to "stored-a", "profile" to "other")) }.isFailure)
        assertTrue("Rejected before any request", stock.requests.isEmpty())
        val foreignRows = Stock().apply { active = Stock.rows("active", 2) + Stock.rows("foreign", 1, profile = "other") }
        assertTrue("A row explicitly owned by another profile fails closed", runCatching { list(client(foreignRows)) }.isFailure)
    }

    @Test fun optionalPluginFailureNeverBreaksNativeHistory() = runBlocking<Unit> {
        for (status in listOf(401, 404, 500)) {
            val stock = Stock().apply { pluginStatus = status }; val probe = SocketProbe(); val c = client(stock, probe)
            assertEquals("plugin $status", 3, ids(list(c)).size)
            val transcript = c.get("/api/session", mapOf("session_id" to "stored-a"))
            assertEquals("plugin $status", "stored-a", transcript.getString("session_id"))
            assertEquals(3, transcript.getJSONArray("messages").length())
            assertFalse(transcript.optBoolean("voice_transcripts_available", false))
            assertTrue(stock.pluginHistory().isEmpty())
            assertTrue(probe.opened.isEmpty())
        }
    }

    @Test fun nativeFailuresAndMalformedResponsesAreErrorsNotEmptySuccess() = runBlocking<Unit> {
        fun failing(path: Regex, code: Int, body: String) = Stock().apply { override = { if (path.matches(it.url.encodedPath)) code to body else null } }
        val listPath = Regex("/api/sessions")
        for (code in listOf(401, 403, 500)) {
            val error = runCatching { list(client(failing(listPath, code, json("detail" to "fixture").toString()))) }.exceptionOrNull()
            assertTrue("list $code: $error", error is ApiFailure && error.status == code)
        }
        for (body in listOf("""{"unexpected":true}""", """{"sessions":"not-a-list"}""", "<html>login</html>")) {
            assertTrue("malformed list $body", runCatching { list(client(failing(listPath, 200, body))) }.isFailure)
        }
        val messagesPath = Regex("/api/sessions/stored-a/messages")
        for (code in listOf(401, 404, 500)) {
            val error = runCatching { client(failing(messagesPath, code, json("detail" to "fixture").toString())).get("/api/session", mapOf("session_id" to "stored-a")) }.exceptionOrNull()
            assertTrue("messages $code: $error", error is ApiFailure && error.status == code)
        }
        for (body in listOf("""{"session_id":"stored-a","profile":"work"}""", """{"session_id":"stored-a","profile":"work","messages":"x"}""", "<html>login</html>")) {
            assertTrue("malformed transcript $body", runCatching { client(failing(messagesPath, 200, body)).get("/api/session", mapOf("session_id" to "stored-a")) }.isFailure)
        }
        val missing = runCatching { client(Stock()).get("/api/session", mapOf("session_id" to "missing-session")) }.exceptionOrNull()
        assertTrue("An unknown conversation stays a 404 for the caller's missing-conversation path", missing is ApiFailure && missing.status == 404)
    }

    @Test fun passiveTranscriptProjectsStockMessagesWithoutResumingAnAgent() = runBlocking<Unit> {
        val stock = Stock(); val probe = SocketProbe(); val c = client(stock, probe)
        val transcript = c.get("/api/session", mapOf("session_id" to "stored-a"))
        assertEquals("stored-a", transcript.getString("session_id"))
        assertEquals("work", transcript.getString("profile"))
        assertEquals("Fixture title", transcript.getString("title"))
        val messages = transcript.getJSONArray("messages")
        assertEquals(listOf("user", "assistant", "tool"), (0 until messages.length()).map { messages.getJSONObject(it).getString("role") })
        assertEquals(listOf("fixture question", "fixture answer", "fixture tool output"), (0 until messages.length()).map { messages.getJSONObject(it).getString("content") })
        assertEquals("call-1", messages.getJSONObject(2).getString("tool_call_id"))
        assertEquals("terminal", messages.getJSONObject(1).getJSONArray("tool_calls").getJSONObject(0).getString("name"))
        assertEquals(1_000L, messages.getJSONObject(0).getLong("timestamp"))
        assertFalse("A missing time stays unknown", messages.getJSONObject(1).has("timestamp") && !messages.getJSONObject(1).isNull("timestamp"))
        assertTrue("No runtime identity is invented", transcript.optString("runtime_session_id").isBlank())
        assertTrue("Browsing is not a live turn", transcript.optString("active_stream_id").isBlank())
        assertEquals("stored-a", transcript.getString("stored_session_id"))
        assertEquals("The dashboard's numeric row id is preserved as the gateway row_id", 41, messages.getJSONObject(0).opt("row_id"))
        assertFalse("A message without a dashboard id gets no row id", messages.getJSONObject(1).has("row_id"))
        assertFalse(transcript.getBoolean("history_truncated"))
        assertTrue("An unchanged id needs no descendant lookup", stock.requests.none { it.url.encodedPath.endsWith("/latest-descendant") })
        val reads = stock.requests.filter { it.url.encodedPath == "/api/sessions/stored-a/messages" }
        assertEquals("One bounded newest window", 1, reads.size)
        assertEquals("latest", reads.single().url.queryParameter("order"))
        assertEquals("500", reads.single().url.queryParameter("limit"))
        assertEquals("0", reads.single().url.queryParameter("offset") ?: "0")
        assertEquals("false", reads.single().url.queryParameter("inline_images"))
        assertTrue(stock.pluginHistory().isEmpty())
        assertProfiled(stock)
        assertTrue("No session.resume/history socket for passive browsing", probe.opened.isEmpty())
    }

    @Test fun photoHistoryBeyond32MiBKeepsTextCanonicalFilesAndLazyLegacyImages() = runBlocking {
        val image = "data:image/jpeg;base64," + "A".repeat(12 * 1024 * 1024)
        val stock = Stock().apply {
            messages = (1..3).map { i -> json("id" to i, "role" to "user", "content" to JSONArray()
                .put(json("type" to "text", "text" to "Photo $i\n@image:/workspace/photo-$i.jpg"))
                .put(json("type" to "image_url", "image_url" to json("url" to image)))) }
        }
        assertTrue("The original server page really exceeds the unchanged network cap", JSONArray(stock.messages).toString().toByteArray().size > 32 * 1024 * 1024)
        val c = client(stock)
        val history = c.get("/api/session", mapOf("session_id" to "stored-a"))
        assertTrue(history.toString().length < 10_000)
        assertEquals(3, history.getJSONArray("messages").length())
        for (i in 1..3) {
            val row = history.getJSONArray("messages").getJSONObject(i - 1)
            assertTrue(row.getString("content").contains("Photo $i"))
            val attachment = row.getJSONArray("attachments").getJSONObject(0)
            val saved = resolveAttachmentReference(attachment, c.scope.session("stored-a")) as NativeReference.HistoryImage
            assertEquals("/workspace/photo-$i.jpg", attachment.getString("path"))
            assertEquals("stored-a", saved.sessionId)
            assertEquals(i.toLong(), saved.rowId)
            assertEquals(0, saved.imageIndex)
        }
        stock.messages = listOf(json("id" to 77, "role" to "user", "content" to JSONArray()
            .put(json("type" to "text", "text" to "Old photo"))
            .put(json("type" to "image_url", "image_url" to json("url" to image)))))
        val legacy = c.get("/api/session", mapOf("session_id" to "stored-a"))
        val receipt = legacy.getJSONArray("messages").getJSONObject(0).getJSONArray("attachments").getJSONObject(0)
        val ref = resolveAttachmentReference(receipt, c.scope.session("stored-a")) as NativeReference.HistoryImage
        assertEquals(77L, ref.rowId)
        val downloaded = c.historyImage(ref)
        assertEquals("image/jpeg", downloaded.mime)
        assertEquals(9 * 1024 * 1024, downloaded.bytes.size)
        val lazy = stock.requests.last()
        assertEquals("/api/sessions/stored-a/messages/around", lazy.url.encodedPath)
        assertEquals("77", lazy.url.queryParameter("row_id"))
        assertEquals("1", lazy.url.queryParameter("limit"))
        assertEquals("work", lazy.url.queryParameter("profile"))
    }

    @Test fun savedPhotoBytesWinOverUnchangedChangedOrMissingCanonicalFiles() = runBlocking {
        for (fileState in listOf("unchanged", "changed", "missing")) {
            val stock = Stock().apply {
                messages = listOf(json("id" to 77, "role" to "user", "content" to JSONArray()
                    .put(json("type" to "text", "text" to "Two photos\n@image:/workspace/first.png\n@image:/workspace/second.png"))
                    .put(json("type" to "image_url", "image_url" to json("url" to "data:image/png;base64,AQID")))
                    .put(json("type" to "image_url", "image_url" to json("url" to "data:image/jpeg;base64,BAUG")))))
                override = { request -> if (request.url.encodedPath == "/api/fs/download")
                    (if (fileState == "missing") 404 else 200) to (if (fileState == "changed") "replaced bytes" else "original bytes") else null }
            }
            val c = client(stock)
            val row = c.get("/api/session", mapOf("session_id" to "stored-a")).getJSONArray("messages").getJSONObject(0)
            val attachments = row.getJSONArray("attachments")
            assertEquals(fileState, 2, attachments.length())
            assertTrue("Saved bytes are fetched only when opened", stock.requests.none { it.url.encodedPath.endsWith("/around") })
            repeat(2) { index ->
                val ref = resolveAttachmentReference(attachments.getJSONObject(index), c.scope.session("stored-a")) as NativeReference.HistoryImage
                assertEquals(77L, ref.rowId); assertEquals(index, ref.imageIndex)
                val saved = c.historyImage(ref)
                assertArrayEquals(fileState, if (index == 0) byteArrayOf(1, 2, 3) else byteArrayOf(4, 5, 6), saved.bytes)
                assertEquals(if (index == 0) "image/png" else "image/jpeg", saved.mime)
            }
            assertTrue("Mutable files must not replace the saved photo: $fileState", stock.requests.none { it.url.encodedPath == "/api/fs/download" })
            assertProfiled(stock)
        }
    }

    @Test fun repeatedCanonicalPathKeepsEachSavedPhotoOccurrence() = runBlocking {
        val stock = Stock().apply {
            messages = listOf(json("id" to 77, "role" to "user", "content" to JSONArray()
                .put(json("type" to "text", "text" to "Two originals\n@image:/workspace/photo.png\n@image:/workspace/photo.png"))
                .put(json("type" to "image_url", "image_url" to json("url" to "data:image/png;base64,AQID")))
                .put(json("type" to "image_url", "image_url" to json("url" to "data:image/jpeg;base64,BAUG")))))
            override = { request -> if (request.url.encodedPath == "/api/fs/download") 200 to "replaced file bytes" else null }
        }
        val c = client(stock)
        val history = c.get("/api/session", mapOf("session_id" to "stored-a"))
        assertTrue("The transcript stays compact", history.toString().length < 2_000)
        assertFalse(history.toString().contains("base64"))
        assertEquals(500, history.getInt("history_limit"))
        val attachments = history.getJSONArray("messages").getJSONObject(0).getJSONArray("attachments")
        assertEquals(2, attachments.length())
        val refs = (0 until attachments.length()).map { index ->
            val receipt = attachments.getJSONObject(index)
            assertEquals("/workspace/photo.png", receipt.getString("path"))
            assertEquals("photo.png", receipt.getString("name"))
            resolveAttachmentReference(receipt, c.scope.session("stored-a"))
        }
        assertEquals(listOf(NativeReference.HistoryImage("stored-a", 77, 0), NativeReference.HistoryImage("stored-a", 77, 1)), refs)
        assertTrue("Originals load only when opened", stock.requests.none { it.url.encodedPath.endsWith("/around") })
        refs.filterIsInstance<NativeReference.HistoryImage>().forEachIndexed { index, ref ->
            val saved = c.historyImage(ref)
            assertArrayEquals(if (index == 0) byteArrayOf(1, 2, 3) else byteArrayOf(4, 5, 6), saved.bytes)
            assertEquals(if (index == 0) "image/png" else "image/jpeg", saved.mime)
        }
        val compact = stock.requests.single { it.url.encodedPath == "/api/sessions/stored-a/messages" }
        assertEquals("false", compact.url.queryParameter("inline_images"))
        assertEquals("500", compact.url.queryParameter("limit"))
        val opened = stock.requests.filter { it.url.encodedPath.endsWith("/around") }
        assertEquals(2, opened.size)
        assertTrue(opened.all { it.url.encodedPath == "/api/sessions/stored-a/messages/around" && it.url.queryParameter("row_id") == "77" && it.url.queryParameter("limit") == "1" })
        assertTrue("The mutable path never replaces either original", stock.requests.none { it.url.encodedPath in setOf("/api/fs/download", "/api/file/raw", "/api/media") })
        assertProfiled(stock)
    }

    @Test fun pathOnlyPhotosKeepNativeFileReferencesAndMixedUnmatchedPathsStayAvailable() = runBlocking {
        val stock = Stock().apply {
            messages = listOf(
                json("id" to 76, "role" to "user", "content" to "@image:/workspace/path-only.png"),
                json("id" to 77, "role" to "user", "content" to JSONArray()
                    .put(json("type" to "text", "text" to "@image:/workspace/first.png\n@image:/workspace/second.png"))
                    .put(json("type" to "image_url", "image_url" to json("url" to "data:image/png;base64,AQID")))))
        }
        val c = client(stock)
        val messages = c.get("/api/session", mapOf("session_id" to "stored-a")).getJSONArray("messages")
        val path = resolveAttachmentReference(messages.getJSONObject(0).getJSONArray("attachments").getJSONObject(0), c.scope.session("stored-a")) as NativeReference.LocalMedia
        assertEquals("/workspace/path-only.png", path.path)
        val mixed = messages.getJSONObject(1).getJSONArray("attachments")
        val refs = (0 until mixed.length()).map { resolveAttachmentReference(mixed.getJSONObject(it), c.scope.session("stored-a")) }
        assertEquals(2, refs.filterIsInstance<NativeReference.LocalMedia>().size)
        assertEquals(listOf(NativeReference.HistoryImage("stored-a", 77, 0)), refs.filterIsInstance<NativeReference.HistoryImage>())
    }

    @Test fun historyCarriesTheRawDisplayedBaselineEvenWhenANewerRowArrivesBeforeWatching() = runBlocking {
        val stock = Stock(); val c = client(stock)
        val initial = c.get("/api/session", mapOf("session_id" to "stored-a"))
        val baseline = displayedNativeHistoryStamp(initial)
        assertNotNull(baseline)
        stock.messages = stock.messages + json("id" to 99, "role" to "assistant", "content" to "Landed before watcher startup")
        val unread = c.nativeRequest("/api/sessions/stored-a", params = mapOf("profile" to "work"))
        assertTrue(nativeHistoryNeedsRefresh(baseline, nativeHistoryStamp(unread)))
        val reconciled = c.get("/api/session", mapOf("session_id" to "stored-a"))
        assertEquals("Landed before watcher startup", reconciled.getJSONArray("messages").getJSONObject(3).getString("content"))
        assertFalse(nativeHistoryNeedsRefresh(displayedNativeHistoryStamp(reconciled), nativeHistoryStamp(unread)))
    }

    @Test fun compressedInlineOnlyImageUsesABoundedFallbackAndRejectsAShiftedRow() = runBlocking {
        val stock = Stock().apply {
            compressedTip = "stored-a-tip"
            messages = listOf(json("id" to 7, "role" to "user", "content" to JSONArray()
                .put(json("type" to "text", "text" to "Ancestor photo"))
                .put(json("type" to "image_url", "image_url" to json("url" to "data:image/png;base64,AQID")))))
            override = { request -> if (request.url.encodedPath.endsWith("/around")) 404 to json("detail" to "Prompt not found").toString() else null }
        }
        val c = client(stock)
        assertArrayEquals(byteArrayOf(1, 2, 3), c.historyImage(NativeReference.HistoryImage("stored-a", 7, 0)).bytes)
        val raw = stock.requests.single { it.url.queryParameter("inline_images") == "true" }
        assertEquals("1", raw.url.queryParameter("limit")); assertEquals("0", raw.url.queryParameter("offset"))
        stock.override = { request -> when {
            request.url.encodedPath.endsWith("/around") -> 404 to json("detail" to "Prompt not found").toString()
            request.url.queryParameter("inline_images") == "true" -> 200 to json("profile" to "work", "session_id" to "stored-a-tip", "messages" to JSONArray().put(json("id" to 8, "role" to "user", "content" to JSONArray()))).toString()
            else -> null
        } }
        assertTrue("Never preview a neighbouring row after an offset race", runCatching { c.historyImage(NativeReference.HistoryImage("stored-a", 7, 0)) }.isFailure)
    }

    @Test fun exactLazyHistoryRouteRejectsOtherIdentitiesAndPolicyExpansions() = runBlocking {
        assertTrue(NativeOperationPolicy.direct("/api/sessions/stored-a/messages/around", "GET"))
        for (path in listOf("/api/sessions/../messages/around", "/api/sessions/stored-a/messages/around/other", "/api/sessions/stored-a/messages/evil"))
            assertFalse(path, NativeOperationPolicy.direct(path, "GET"))
        assertFalse(NativeOperationPolicy.direct("/api/sessions/stored-a/messages/around", "POST"))
        for (field in listOf("profile", "session_id")) {
            val stock = Stock().apply { override = { request -> if (request.url.encodedPath.endsWith("/around"))
                200 to json("profile" to "work", "session_id" to "stored-a", "messages" to JSONArray().put(json("id" to 77, "role" to "user"))).put(field, "foreign").toString() else null } }
            assertTrue(runCatching { client(stock).historyImage(NativeReference.HistoryImage("stored-a", 77, 0)) }.isFailure)
        }
        val wrongRow = Stock().apply { override = { request -> if (request.url.encodedPath.endsWith("/around"))
            200 to json("profile" to "work", "session_id" to "stored-a", "messages" to JSONArray().put(json("id" to 78, "role" to "user"))).toString() else null } }
        assertTrue(runCatching { client(wrongRow).historyImage(NativeReference.HistoryImage("stored-a", 77, 0)) }.isFailure)
    }

    @Test fun newestWindowIsBoundedAndSaysSo() = runBlocking<Unit> {
        val stock = Stock().apply { messages = (0 until 650).map { json("role" to if (it % 2 == 0) "user" else "assistant", "content" to "m$it") } }
        val transcript = client(stock).get("/api/session", mapOf("session_id" to "stored-a"))
        val messages = transcript.getJSONArray("messages")
        assertEquals(500, messages.length())
        assertEquals("m150", messages.getJSONObject(0).getString("content"))
        assertEquals("m649", messages.getJSONObject(499).getString("content"))
        assertTrue("A full window may hide older messages", transcript.getBoolean("history_truncated"))
        assertEquals(500, transcript.getInt("history_limit"))
        assertEquals(1, stock.requests.count { it.url.encodedPath == "/api/sessions/stored-a/messages" })
    }

    @Test fun emptyDraftShellStaysEmptyAndUntruncated() = runBlocking<Unit> {
        val transcript = client(Stock()).get("/api/session", mapOf("session_id" to "empty-draft"))
        assertEquals("empty-draft", transcript.getString("session_id"))
        assertEquals(0, transcript.getJSONArray("messages").length())
        assertFalse(transcript.getBoolean("history_truncated"))
        assertTrue(transcript.optString("active_stream_id").isBlank())
    }

    @Test fun aFullNewestWindowKeepsHermesCursorWithoutAnOlderRead() = runBlocking<Unit> {
        val stock = Stock()
        val sockets = SocketProbe()
        stock.override = { request -> when (request.url.encodedPath) {
            "/api/sessions/stored-a" -> 200 to json("id" to "stored-a", "profile" to "work", "message_count" to 501).toString()
            "/api/sessions/stored-a/messages" -> {
                val cursor = request.url.queryParameter("before_cursor")
                val ids = if (cursor == "opaque-cursor") 1..1 else 2..501
                200 to json("session_id" to "stored-a", "profile" to "work",
                    "messages" to JSONArray(ids.map { json("id" to it, "role" to "user", "content" to "Message $it", "message_uid" to "uid-$it") }),
                    "pagination" to json("has_more" to (cursor == null), "next_cursor" to "opaque-cursor".takeIf { cursor == null })).toString()
            }
            else -> null
        } }
        val operations = NativeOperations(client(stock, sockets))
        val answer = operations.passiveHistory("stored-a")
        assertEquals("opaque-cursor", answer.optString("_history_next_cursor"))
        assertEquals(500, answer.rows("messages").size)
        val passiveRead = stock.requests.single { it.url.encodedPath.endsWith("/messages") }.url
        assertNull(passiveRead.queryParameter("before_cursor"))
        val (older, next) = operations.olderHistory("stored-a", answer.getString("stored_session_id"), answer.getString("_history_next_cursor"))
        assertEquals(1L, older.single().getLong("row_id"))
        assertEquals("", next)
        val olderRead = stock.requests.last { it.url.encodedPath.endsWith("/messages") }.url
        assertEquals("opaque-cursor", olderRead.queryParameter("before_cursor"))
        assertEquals("200", olderRead.queryParameter("limit"))
        for (key in listOf("order", "profile", "include_compacted", "inline_images", "tool_preview_chars")) {
            assertEquals(key, passiveRead.queryParameter(key), olderRead.queryParameter(key))
        }
        assertTrue(sockets.opened.isEmpty())
    }

    @Test fun anOlderCaptionReadRequiresThePluginsWindowReceipt() = runBlocking<Unit> {
        val from = 1_800_000_000_000L
        val before = from + 10_000
        val window = "$from:$before"
        for ((status, understands, truncated) in listOf(Triple(200, false, false), Triple(200, true, false), Triple(200, true, true), Triple(503, false, false))) {
            val reads = CopyOnWriteArrayList<String?>()
            val c = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "work"), null) { builder ->
                builder.addInterceptor { chain ->
                    val request = chain.request()
                    assertTrue(request.url.encodedPath.endsWith("/stored-a/voice-history"))
                    reads += request.url.queryParameter("caption_window")
                    if (understands && !truncated) Thread.sleep(1_700) // a poor line; the first look's limit is 1.5 s
                    val event = json("event_id" to "call-a:user:1", "call_id" to "call-a", "session_id" to "stored-a",
                        "role" to "user", "text" to "In this window", "caption_at_ms" to from, "duration_s" to 185)
                    val body = json("session_id" to "stored-a", "profile" to "work", "events" to JSONArray().put(event), "truncated" to truncated)
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                        .apply { if (understands) header("X-Beacon-Caption-Window", window) }
                        .body(body.toString().toResponseBody("application/json".toMediaType())).build()
                }
            }
            try {
                val result = runCatching { NativeOperations(c).olderCaptions("stored-a", from, before) }
                if (truncated || status == 503) assertTrue("an unsettled window must be retried", result.isFailure)
                else {
                    val messages = result.getOrThrow()
                    assertEquals(if (understands) listOf("In this window") else emptyList(), messages?.first.orEmpty().map { it.text })
                    assertEquals(if (understands) 185L else null, messages?.second?.get("call-a"))
                }
                assertEquals(listOf(window), reads)
            } finally { c.closeNative() }
        }
    }

    @Test fun compressedHistoryKeepsTheRequestedIdentityAndIncludesAncestors() = runBlocking<Unit> {
        val stock = Stock().apply {
            compressedTip = "stored-a-tip"
            messages = listOf(
                json("id" to 1L, "session_id" to "stored-a", "role" to "user", "content" to "ancestor question before compression"),
                json("id" to 2L, "session_id" to "stored-a", "role" to "assistant", "content" to "ancestor answer"),
                json("id" to 9L, "session_id" to "stored-a-tip", "role" to "user", "content" to "question after compression"),
            )
        }
        val probe = SocketProbe()
        val transcript = client(stock, probe).get("/api/session", mapOf("session_id" to "stored-a"))
        assertEquals("The UI keeps the conversation it asked for", "stored-a", transcript.getString("session_id"))
        assertEquals("The resolved descendant is exposed deliberately", "stored-a-tip", transcript.getString("stored_session_id"))
        val messages = transcript.getJSONArray("messages")
        assertEquals(listOf("ancestor question before compression", "ancestor answer", "question after compression"), (0 until messages.length()).map { messages.getJSONObject(it).getString("content") })
        assertTrue(transcript.optString("runtime_session_id").isBlank())
        val chains = stock.requests.filter { it.url.encodedPath == "/api/sessions/stored-a/latest-descendant" }
        assertEquals("One chain check, only because the id changed", 1, chains.size)
        assertProfiled(stock)
        assertTrue(probe.opened.isEmpty())
    }

    @Test fun aChangedIdWithoutAProvenChainIsRejected() = runBlocking<Unit> {
        fun descendants(path: List<String>, session: String = "stored-a-tip", requested: String = "stored-a", changed: Any = true, profile: String? = null) =
            json("requested_session_id" to requested, "session_id" to session, "path" to JSONArray(path), "changed" to changed).apply { profile?.let { put("profile", it) } }
        val broken = mapOf(
            "chain ends elsewhere" to descendants(listOf("stored-a", "stored-a-mid", "other-tip"), session = "other-tip"),
            "returned target differs" to descendants(listOf("stored-a", "stored-a-tip"), session = "other-tip"),
            "path starts elsewhere" to descendants(listOf("other-root", "stored-a-tip")),
            "requested id differs" to descendants(listOf("stored-a", "stored-a-tip"), requested = "other-root"),
            "not marked changed" to descendants(listOf("stored-a", "stored-a-tip"), changed = false),
            "foreign profile" to descendants(listOf("stored-a", "stored-a-tip"), profile = "other"),
            "single entry" to descendants(listOf("stored-a-tip")),
            "empty path" to descendants(emptyList()),
            "unsafe entry" to descendants(listOf("stored-a", "../auth/me", "stored-a-tip")),
            "cycle" to descendants(listOf("stored-a", "stored-a-tip", "stored-a", "stored-a-tip")),
            "unbounded" to descendants(listOf("stored-a") + (1..600).map { "mid-$it" } + "stored-a-tip"),
        )
        for ((reason, body) in broken) {
            val stock = Stock().apply { compressedTip = "stored-a-tip"; chain = body }
            assertTrue(reason, runCatching { client(stock).get("/api/session", mapOf("session_id" to "stored-a")) }.isFailure)
        }
        val missing = Stock().apply { compressedTip = "stored-a-tip"; override = { if (it.url.encodedPath.endsWith("/latest-descendant")) 404 to json("detail" to "fixture").toString() else null } }
        val error = runCatching { client(missing).get("/api/session", mapOf("session_id" to "stored-a")) }.exceptionOrNull()
        assertTrue("No chain endpoint means no proven chain: $error", error is ApiFailure && error.status == 404)
        val explicit = Stock().apply { compressedTip = "stored-a-tip"; chain = descendants(listOf("stored-a", "stored-a-tip"), profile = "work") }
        assertEquals("stored-a-tip", client(explicit).get("/api/session", mapOf("session_id" to "stored-a")).getString("stored_session_id"))
    }

    @Test fun aStalledVoiceArchiveIsBoundedWhileExternalCancellationStillCancels() = runBlocking<Unit> {
        val stalled = Stock().apply { hangVoice = true }
        val started = System.nanoTime()
        val transcript = client(stalled).get("/api/session", mapOf("session_id" to "stored-a"))
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(3, transcript.getJSONArray("messages").length())
        assertFalse(transcript.getBoolean("voice_transcripts_available"))
        assertTrue("The stalled optional read was cancelled", stalled.voiceCancelled)
        assertTrue("Native history is not held for the optional read: $elapsedMs ms", elapsedMs < 6_000)

        val held = Stock().apply { hangVoice = true }
        val c = client(held)
        val outcome = kotlinx.coroutines.CompletableDeferred<Throwable?>()
        val job = launch(kotlinx.coroutines.Dispatchers.Default) {
            try { c.get("/api/session", mapOf("session_id" to "stored-a")); outcome.complete(null) }
            catch (e: Throwable) { outcome.complete(e); throw e }
        }
        assertTrue(kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { held.voiceStarted.await(5, java.util.concurrent.TimeUnit.SECONDS) })
        job.cancel()
        val failure = kotlinx.coroutines.withTimeout(6_000) { outcome.await() }
        assertTrue("A caller's cancellation is not turned into an unavailable-voice success: $failure", failure is kotlinx.coroutines.CancellationException)
        kotlinx.coroutines.withTimeout(6_000) { job.join() }
    }

    @Test fun transcriptRejectsForeignIdentityProfileAndUnsafeIds() = runBlocking<Unit> {
        fun rewriting(field: String, value: String) = Stock().apply {
            override = { request ->
                if (request.url.encodedPath == "/api/sessions/stored-a/messages") {
                    200 to json("session_id" to "stored-a", "profile" to "work", "messages" to JSONArray(), "pagination" to json("limit" to 500, "offset" to 0, "order" to "latest", "returned" to 0)).put(field, value).toString()
                } else null
            }
        }
        assertTrue("Another conversation's transcript is rejected", runCatching { client(rewriting("session_id", "other-session")).get("/api/session", mapOf("session_id" to "stored-a")) }.isFailure)
        assertTrue("Another profile's transcript is rejected", runCatching { client(rewriting("profile", "other")).get("/api/session", mapOf("session_id" to "stored-a")) }.isFailure)
        for (unsafe in listOf("../auth/me", "a/b", "", "x".repeat(300))) {
            val stock = Stock()
            assertTrue("unsafe id $unsafe", runCatching { client(stock).get("/api/session", mapOf("session_id" to unsafe)) }.isFailure)
            assertTrue(stock.requests.isEmpty())
        }
    }

    /** A chat's rows are copied one by one: that never happens on the caller's thread, which draws. */
    @Test(timeout = 15_000) fun aChatAndTheListAreMappedAwayFromTheCaller() = runBlocking<Unit> {
        val c = client(Stock())
        val turns = AtomicInteger()
        val executor = Executors.newSingleThreadExecutor()
        val drawing = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { turns.incrementAndGet(); executor.execute(block) }
        }
        try {
            for ((path, query) in listOf("/api/session" to mapOf("session_id" to "stored-a"), "/api/sessions" to mapOf("include_archived" to "0"))) withContext(drawing) {
                turns.set(0)
                c.get(path, query)
                assertEquals("$path: the caller's thread only takes the answer", 1, turns.get())
            }
        } finally { executor.shutdown() }
    }

    /** Each event of a reply shares what Hermes sent; copying it wrote and parsed the event once more on the thread that draws. */
    @Test fun anEventOfAReplyIsNotParsedTwice() {
        val module = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
        val stream = File(module, "src/main/java/dev/hermes/android/data/NativeOperations.kt").readText().replace("\r\n", "\n").substringAfter("    suspend fun stream(path: String").substringBefore("\n    }\n")
        assertTrue(stream.contains("c.nativeEvents { raw ->"))
        assertFalse(stream.contains(".copy()"))
    }
}
