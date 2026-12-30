package dev.hermes.android.data

import dev.hermes.android.core.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 113: the chat a Kanban card's From line names, resolved by id with the audit's rules. */
class ChatOriginJvmTest {
    private fun client(sent: MutableList<Request>, fail: (Request) -> Throwable? = { null }, answer: (Request) -> Pair<Int, JSONObject>) = BeaconClient(
        AuthContext("https://native.example", emptyList(), owner = "owner", profile = "default", backend = "hermes-dashboard"), null,
        configureHttp = { builder -> builder.addInterceptor { chain ->
            val request = chain.request(); sent += request; fail(request)?.let { throw it }
            val (code, body) = answer(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message(if (code == 200) "OK" else "No")
                .body(body.toString().toResponseBody("application/json".toMediaType())).build()
        } },
    )
    private fun profileOf(request: Request) = request.url.queryParameter("profile").orEmpty()
    private suspend fun CoroutineScope.resolve(origins: ChatOrigins, client: BeaconClient, chatId: String, createdBy: String = "",
        catalog: List<String> = listOf("default", "coder"), catalogKnown: Boolean = true, cycle: Long = 1L) =
        origins.resolve(this, client, "owner-key", "default", chatId, createdBy, catalog, catalogKnown, cycle)

    @Test fun creatingProfileIsAskedFirstAndAloneWhenItHasTheChat() = runBlocking {
        assertEquals(listOf("coder", "default", "academic"), chatOriginProfiles("default", "coder", listOf("default", "coder", "academic")))
        val sent = mutableListOf<Request>()
        val reader = client(sent) { request ->
            if (request.url.encodedPath == "/api/sessions/chat-1" && profileOf(request) == "coder")
                200 to json("id" to "chat-1", "title" to "Coder chat", "source" to "android", "profile" to "coder")
            else 500 to json("detail" to "unexpected profile asked")
        }
        assertEquals(ChatOrigin("chat-1", "Coder chat", "android", "coder"), resolve(ChatOrigins(), reader, "chat-1", createdBy = "coder", catalog = listOf("default", "coder", "academic")))
        assertEquals(listOf("coder"), sent.map(::profileOf))
    }

    @Test fun memberRolesAreNotProfilesUnlessTheListNamesThem() {
        for (role in listOf("worker", "dashboard", "decomposer", "custom")) assertEquals(listOf("default", "coder"), chatOriginProfiles("default", role, listOf("default", "coder")))
        assertEquals(listOf("worker", "default", "coder"), chatOriginProfiles("default", "worker", listOf("worker", "default", "coder")))
        assertEquals(listOf("default"), chatOriginProfiles("default", "coder", emptyList()))
        assertEquals(listOf("default", "coder"), chatOriginProfiles(" default ", "decomposer", listOf("", "coder", "default", " coder ")))
    }

    @Test fun anAnswerWithAnotherIdIsRefusedAndTreatedAsNotFound() = runBlocking {
        val sent = mutableListOf<Request>()
        val reader = client(sent) { request -> when (profileOf(request)) {
            "default" -> 200 to json("id" to "another-chat", "title" to "Wrong chat", "profile" to "default")
            "coder" -> 200 to json("id" to "chat-2", "title" to "Right chat", "profile" to "coder")
            else -> 404 to json("detail" to "Session not found")
        } }
        assertEquals(ChatOrigin("chat-2", "Right chat", "", "coder"), resolve(ChatOrigins(), reader, "chat-2"))
        assertEquals(listOf("default", "coder"), sent.map(::profileOf))
        val onlyWrong = mutableListOf<Request>()
        val wrongClient = client(onlyWrong) { request ->
            if (profileOf(request) == "default") 200 to json("id" to "not-the-asked-id", "title" to "Wrong chat")
            else 404 to json("detail" to "Session not found")
        }
        val origins = ChatOrigins()
        assertNull(resolve(origins, wrongClient, "chat-3")); assertNull(origins.cached("owner-key", "chat-3"))
        assertEquals(listOf("default", "coder"), onlyWrong.map(::profileOf))
    }

    @Test fun workRunsAndScheduledRunsShowNoFromLine() = runBlocking {
        for (source in listOf("kanban", "cron")) {
            val sent = mutableListOf<Request>()
            val reader = client(sent) { request ->
                if (profileOf(request) == "default") 200 to json("id" to "chat-$source", "title" to "Run log", "source" to source, "profile" to "default")
                else 500 to json("detail" to "should not be asked")
            }
            val origins = ChatOrigins(); assertNull(resolve(origins, reader, "chat-$source")); assertNull(origins.cached("owner-key", "chat-$source"))
            assertEquals("a suppressed run stops the search", listOf("default"), sent.map(::profileOf))
        }
        var currentSource = "android"; val sent = mutableListOf<Request>()
        val reader = client(sent) { request -> 200 to json("id" to "chat-4", "title" to "Notes", "source" to currentSource, "profile" to profileOf(request)) }
        val origins = ChatOrigins()
        assertEquals("Notes", resolve(origins, reader, "chat-4", cycle = 1L)?.title)
        currentSource = "cron"; assertNull(resolve(origins, reader, "chat-4", cycle = 2L)); assertNull(origins.cached("owner-key", "chat-4"))
    }

    @Test fun endedSignInStopsAfterOneRequest() = runBlocking {
        assertTrue(chatOriginStopsLookup(NativeAuthExpiredException())); assertTrue(chatOriginStopsLookup(LoopbackSessionRefreshFailed()))
        assertTrue(chatOriginStopsLookup(CachedIdentityMismatch())); assertTrue(chatOriginStopsLookup(ApiFailure(401, "Unauthorized")))
        assertFalse(chatOriginStopsLookup(ApiFailure(403, "Forbidden"))); assertFalse(chatOriginStopsLookup(java.io.IOException("offline")))
        for (failure in listOf({ NativeAuthExpiredException() as Throwable }, { LoopbackSessionRefreshFailed() }, { CachedIdentityMismatch() })) {
            val sent = mutableListOf<Request>()
            val reader = client(sent, fail = { request -> if (request.url.encodedPath == "/api/sessions/chat-ended") failure() else null }) { 404 to json("detail" to "Session not found") }
            val origins = ChatOrigins()
            assertNull(resolve(origins, reader, "chat-ended")); assertEquals("ended sign-in stops other profiles", listOf("default"), sent.map(::profileOf))
            assertNull(resolve(origins, reader, "chat-ended")); assertEquals(1, sent.size)
            resolve(origins, reader, "chat-ended", cycle = 2L); assertEquals(2, sent.size)
        }
        val sent = mutableListOf<Request>(); val reader = client(sent) { 401 to json("error" to "session_expired") }
        assertNull(resolve(ChatOrigins(), reader, "chat-401")); assertEquals(listOf("default"), sent.map(::profileOf))
        // An ended sign-in keeps the names already read, and a new sign-in asks again in the same opening.
        val fine = client(mutableListOf()) { request -> 200 to json("id" to request.url.pathSegments.last(), "title" to "Kept", "profile" to "default") }
        val ended = client(mutableListOf()) { 401 to json("error" to "session_expired") }
        val origins = ChatOrigins(); resolve(origins, fine, "chat-kept", cycle = 1L)
        assertNull(resolve(origins, ended, "chat-other", cycle = 2L))
        assertEquals("Kept", resolve(origins, ended, "chat-kept", cycle = 2L)?.title)
        assertEquals("Kept", resolve(origins, fine, "chat-other", cycle = 2L)?.title)
    }

    @Test fun notFoundIsRememberedForTheOpeningButAFailedRequestIsNot() = runBlocking {
        val sent = mutableListOf<Request>(); val reader = client(sent) { 404 to json("detail" to "Session not found") }; val origins = ChatOrigins()
        assertNull(resolve(origins, reader, "chat-missing")); assertEquals(listOf("default", "coder"), sent.map(::profileOf))
        assertNull(resolve(origins, reader, "chat-missing")); assertEquals(2, sent.size)
        assertNull(resolve(origins, reader, "chat-missing", cycle = 2L)); assertEquals(4, sent.size)
        var failFirst = true; val retrySent = mutableListOf<Request>()
        val flaky = client(retrySent) { request -> when {
            profileOf(request) == "default" && failFirst -> 500 to json("detail" to "Temporary failure")
            profileOf(request) == "default" -> 200 to json("id" to "chat-retry", "title" to "Recovered", "profile" to "default")
            else -> 500 to json("detail" to "other profile must not be asked")
        } }
        val retry = ChatOrigins(); assertNull(resolve(retry, flaky, "chat-retry")); assertNull(retry.cached("owner-key", "chat-retry"))
        assertEquals(listOf("default"), retrySent.map(::profileOf)); failFirst = false
        assertEquals("Recovered", resolve(retry, flaky, "chat-retry")?.title)
        assertEquals(listOf("default", "default"), retrySent.map(::profileOf)); assertEquals("chat-retry", retry.cached("owner-key", "chat-retry")?.id)
    }

    @Test fun aProfileWithoutAStoreIsSkippedLike404() = runBlocking {
        val sent = mutableListOf<Request>()
        val reader = client(sent) { request -> when (profileOf(request)) {
            "default" -> 503 to json("detail" to "Session store is not initialized. Start this profile's gateway to initialize it.")
            "coder" -> 200 to json("id" to "chat-init", "title" to "Second profile", "source" to "android", "profile" to "coder")
            else -> 404 to json("detail" to "Session not found")
        } }
        assertEquals(ChatOrigin("chat-init", "Second profile", "android", "coder"), resolve(ChatOrigins(), reader, "chat-init"))
        assertEquals(listOf("default", "coder"), sent.map(::profileOf))
    }

    @Test fun keptAnswerShowsImmediatelyAndRefreshesOnlyOnTheNextCycle() = runBlocking {
        var title = "First name"; var fail = false; val sent = mutableListOf<Request>()
        val reader = client(sent) { request -> if (fail) 500 to json("detail" to "Temporary failure")
            else 200 to json("id" to "chat-keep", "title" to title, "source" to "android", "profile" to profileOf(request)) }
        val origins = ChatOrigins()
        assertEquals("First name", resolve(origins, reader, "chat-keep", cycle = 1L)?.title); assertEquals("First name", origins.cached("owner-key", "chat-keep")?.title)
        title = "Second name"; assertEquals("First name", resolve(origins, reader, "chat-keep", cycle = 1L)?.title); assertEquals(1, sent.size)
        assertEquals("Second name", resolve(origins, reader, "chat-keep", cycle = 2L)?.title); assertEquals(2, sent.size)
        fail = true; assertEquals("Second name", resolve(origins, reader, "chat-keep", cycle = 3L)?.title); assertEquals(3, sent.size)
        fail = false; assertEquals("Second name", resolve(origins, reader, "chat-keep", cycle = 4L)?.title); assertEquals(4, sent.size)
    }

    @Test fun cardsOfOneChatShareOneRequest() = runBlocking {
        val sent = mutableListOf<Request>()
        val reader = client(sent) { request -> Thread.sleep(120); 200 to json("id" to "chat-share", "title" to "Shared", "source" to "android", "profile" to profileOf(request)) }
        val origins = ChatOrigins(); val scope = this
        val results = List(6) { async { origins.resolve(scope, reader, "owner-key", "default", "chat-share", "", listOf("default", "coder"), true, 1L) } }.awaitAll()
        assertTrue(results.all { it == ChatOrigin("chat-share", "Shared", "android", "default") }); assertEquals(1, sent.size)
        assertEquals("default", origins.cached("owner-key", "chat-share")?.profile); assertEquals("android", origins.cached("owner-key", "chat-share")?.source)
    }

    @Test fun compressedChatGetsTheNewestNameButKeepsItsOwnIdentity() = runBlocking {
        val sent = mutableListOf<Request>()
        val reader = client(sent) { request -> when (request.url.encodedPath) {
            "/api/sessions/chat-old" -> 200 to json("id" to "chat-old", "title" to "", "end_reason" to "compression", "profile" to "default")
            "/api/sessions/chat-old/latest-descendant" -> 200 to json("requested_session_id" to "chat-old", "session_id" to "chat-tip",
                "path" to JSONArray(listOf("chat-old", "chat-tip")), "changed" to true)
            "/api/sessions/chat-tip" -> 200 to json("id" to "chat-tip", "title" to "Compressed notes", "profile" to "default")
            else -> 404 to json("detail" to "Session not found")
        } }
        val origins = ChatOrigins(); val origin = resolve(origins, reader, "chat-old")
        assertEquals(ChatOrigin("chat-old", "Compressed notes", "", "default"), origin)
        assertEquals(listOf("/api/sessions/chat-old", "/api/sessions/chat-old/latest-descendant", "/api/sessions/chat-tip"), sent.map { it.url.encodedPath })
        assertEquals("the card keeps the chat id it asked for", "chat-old", origins.cached("owner-key", "chat-old")?.id)
        val badSent = mutableListOf<Request>()
        val bad = client(badSent) { request -> when (request.url.encodedPath) {
            "/api/sessions/chat-old2" -> 200 to json("id" to "chat-old2", "title" to "", "end_reason" to "compression", "profile" to "default")
            "/api/sessions/chat-old2/latest-descendant" -> 200 to json("requested_session_id" to "chat-old2", "session_id" to "chat-tip",
                "path" to JSONArray(listOf("chat-old2", "chat-tip")), "changed" to false)
            else -> 404 to json("detail" to "Session not found")
        } }
        assertEquals(ChatOrigin("chat-old2", "", "", "default"), resolve(ChatOrigins(), bad, "chat-old2")); assertEquals(2, badSent.size)
    }

    @Test fun listedRowCarriesTheCompressedLineageAndSuppressionStillApplies() {
        val row = json("id" to "chat-tip", "title" to "  Compressed notes ", "profile" to "coder", "source" to "telegram")
        assertEquals(ChatOrigin("chat-tip", "Compressed notes", "telegram", "coder"), chatOriginOf(row, "default"))
        assertTrue(chatOriginShown("telegram")); assertFalse(chatOriginShown("kanban")); assertFalse(chatOriginShown("cron"))
        assertEquals("", chatOriginSource(json("session_source" to "telegram", "raw_source" to "telegram", "source_tag" to "telegram")))
    }
}
