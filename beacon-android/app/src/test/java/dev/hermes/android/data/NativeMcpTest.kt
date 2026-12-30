package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class NativeMcpTest {
    private data class Seen(val method: String, val path: String, val query: Map<String, String>, val body: JSONObject?)

    private class Fixture(private val answer: (Seen) -> JSONObject) {
        val seen = CopyOnWriteArrayList<Seen>()

        fun client(profile: String = "work"): BeaconClient = BeaconClient(
            AuthContext(
                "https://mcp-fixture.example",
                emptyList(),
                owner = "owner",
                profile = profile,
                nativeProvider = "basic",
            ),
            null,
        ) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val body = request.body?.let { written ->
                    val buffer = Buffer()
                    written.writeTo(buffer)
                    if (buffer.size == 0L) null else JSONObject(buffer.readUtf8())
                }
                val found = Seen(
                    request.method,
                    request.url.encodedPath,
                    request.url.queryParameterNames.associateWith { request.url.queryParameter(it).orEmpty() },
                    body,
                )
                seen += found
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("Fixture")
                    .body(answer(found).toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
    }

    @Test fun pasteParserAcceptsHermesJsonAndPlainUrls() {
        val draft = parseMcpPaste("""{"name":"example-oauth","url":"https://example.com/mcp","auth":"oauth"}""")
        assertEquals("example-oauth", draft.name)
        assertEquals("https://example.com/mcp", draft.url)
        assertEquals("oauth", draft.auth)
        val body = draft.toBody("work")
        assertEquals(setOf("name", "url", "auth", "profile"), body.keys().asSequence().toSet())
        assertEquals("work", body.getString("profile"))

        val plain = parseMcpPaste("https://example.com/acme/mcp")
        assertEquals("mcp", plain.name)
        assertEquals("https://example.com/acme/mcp", plain.url)
        assertEquals("none", plain.auth)

        assertTrue(runCatching { parseMcpPaste("""{"name":"bad","url":"https://example.com/mcp","command":"example"}""") }.isFailure)
        assertTrue(runCatching { parseMcpPaste("ftp://example.com/mcp") }.isFailure)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun removalSurvivesThePageAndUndoNeverRecreatesAServer() = runTest {
        val a = Scope("https://example.com", "owner", "a")
        val b = a.copy(profile = "b")
        val removal = McpPendingRemovals(backgroundScope, undoMillis = 10)
        val deleted = mutableListOf<Scope>()
        // The listing omits headers and OAuth settings. Undo leaves the server itself intact.
        removal.schedule(a, "Example tools") { deleted += a; true }
        removal.schedule(b, "Example tools") { deleted += b; true }
        runCurrent()
        assertEquals("Example tools", removal.pending(a)?.name)
        removal.undo(a)
        advanceTimeBy(10)
        runCurrent()
        assertEquals(listOf(b), deleted)
        assertNull(removal.receipt(a))
        assertEquals(McpPendingRemovals.Receipt.Removed, removal.receipt(b))
        assertNull(removal.pending(b))
    }

    @Test fun malformedPasteHasAShortError() {
        val error = runCatching { parseMcpPaste("""{"bearer_token":"fixture-only-marker" """) }.exceptionOrNull()
        assertEquals("Paste a server link or its settings", error?.message)
    }

    @Test fun pasteParserUnwrapsOneMcpServerAndMapsBearerAuthorization() {
        val wrapped = parseMcpPaste("""{"mcpServers":{"files":{"command":"npx","args":["-y","@modelcontextprotocol/server-filesystem","/tmp"]}}}""")
        assertEquals("files", wrapped.name)
        assertEquals("npx", wrapped.command)
        assertEquals(listOf("-y", "@modelcontextprotocol/server-filesystem", "/tmp"), wrapped.args)

        val remote = parseMcpPaste("""{"mcp_servers":{"remote":{"url":"https://example.com/mcp","headers":{"Authorization":"Bearer fixture-token"}}}}""")
        assertEquals("remote", remote.name)
        assertEquals("https://example.com/mcp", remote.url)
        assertEquals("header", remote.auth)
        assertEquals("fixture-token", remote.bearerToken)
        val body = remote.toBody("work")
        assertEquals("header", body.getString("auth"))
        assertEquals("fixture-token", body.getString("bearer_token"))
        assertFalse(body.has("headers"))
    }

    @Test fun pasteParserRefusesMultipleWrappedServersAndUnsupportedHeaders() {
        val multiple = runCatching {
            parseMcpPaste("""{"mcpServers":{"one":{"url":"https://example.com/one"},"two":{"url":"https://example.com/two"}}}""")
        }.exceptionOrNull()?.message
        assertEquals("Paste a server link or its settings", multiple)

        val other = runCatching {
            parseMcpPaste("""{"name":"remote","url":"https://example.com/mcp","headers":{"X-Api-Key":"fixture-token"}}""")
        }.exceptionOrNull()?.message
        assertEquals("Paste a server link or its settings", other)

        val notBearer = runCatching {
            parseMcpPaste("""{"name":"remote","url":"https://example.com/mcp","headers":{"Authorization":"Basic fixture-token"}}""")
        }.exceptionOrNull()?.message
        assertEquals("Add the sign-in token", notBearer)

        val missing = runCatching {
            parseMcpPaste("""{"name":"remote","url":"https://example.com/mcp","headers":{"Authorization":"Bearer "}}""")
        }.exceptionOrNull()?.message
        assertEquals("Add the sign-in token", missing)
    }

    @Test fun encodedServerNameWithASpaceReachesClient() = runBlocking<Unit> {
        val wire = Fixture { json("ok" to true) }
        val client = wire.client()
        try {
            val mcp = NativeMcp(client)
            val draft = parseMcpPaste("""{"name":"Example tools","url":"https://example.com/mcp"}""")
            mcp.add(draft)
            mcp.startOAuth(draft.name)
            mcp.setTools(draft.name, listOf("echo"), null)
            mcp.remove(draft.name)
            assertEquals("Example tools", wire.seen.first().body?.optString("name"))
            val endpoint = "/api/mcp/servers/Example%20tools"
            assertEquals(listOf("$endpoint/auth", "$endpoint/tools", endpoint), wire.seen.drop(1).map { it.path })
            assertEquals("/api/mcp/servers/Tools%20%3F%23%2A",
                client.url("/api/mcp/servers/" + encodeMcpServerName("Tools ?#*")).encodedPath)
            assertTrue(runCatching { client.url("/api/profiles/Example%20tools") }.isFailure)
            for (bad in listOf("%2E%2E", "%2F", "%5C", "%00")) {
                assertTrue(runCatching { client.url("/api/mcp/servers/$bad") }.isFailure)
            }
        } finally {
            client.closeNative()
        }
    }

    @Test fun aToolTapMergesTheLatestFilterForThatServersProfile() = runBlocking<Unit> {
        val name = "Example tools"
        val wire = Fixture { request ->
            val desktopTool = if (request.query["profile"] == "work") "desktop-work" else "desktop-home"
            when (request.method) {
                "GET" -> json("servers" to JSONArray().put(json("name" to name,
                    "tools" to json("exclude" to JSONArray().put(desktopTool)))))
                "PUT" -> json("ok" to true, "tools" to json("exclude" to request.body?.optJSONArray("exclude")))
                else -> error("Unexpected method")
            }
        }
        val work = wire.client()
        val home = wire.client("home")
        try {
            for ((client, desktopTool) in listOf(work to "desktop-work", home to "desktop-home")) {
                val result = NativeMcp(client).setToolEnabled(name, "phone-tool", false)
                assertEquals(listOf(desktopTool, "phone-tool"), parseMcpToolFilter(result.opt("tools")).exclude)
            }
            assertEquals(listOf("GET", "PUT", "GET", "PUT"), wire.seen.map { it.method })
            assertEquals(listOf("work", "work", "home", "home"), wire.seen.map { it.query["profile"] })
        } finally {
            work.closeNative()
            home.closeNative()
        }
    }

    @Test fun toolSwitchesKeepWhitelistAndBlacklistSemantics() {
        val whitelist = parseMcpToolFilter(json("include" to JSONArray().put("read").put("list")))
        assertTrue(mcpToolEnabled(whitelist, "read"))
        assertEquals(false, mcpToolEnabled(whitelist, "write"))

        val withoutRead = toggleMcpTool(whitelist, "read", false)
        assertEquals(listOf("list"), withoutRead.include)
        val withWrite = toggleMcpTool(withoutRead, "write", true)
        assertEquals(listOf("list", "write"), withWrite.include)
        assertNull(withWrite.exclude)

        val blacklist = parseMcpToolFilter(json("exclude" to JSONArray().put("write")))
        assertEquals(false, mcpToolEnabled(blacklist, "write"))
        val allEnabled = toggleMcpTool(blacklist, "write", true)
        assertEquals(emptyList<String>(), allEnabled.exclude)
        assertTrue(mcpToolEnabled(allEnabled, "write"))
        val disabledList = toggleMcpTool(allEnabled, "list", false)
        assertEquals(listOf("list"), disabledList.exclude)
    }

    @Test fun toolSwitchesReadPatternsAsHermesDoesAndRewriteNoSuchList() = runBlocking<Unit> {
        val include = parseMcpToolFilter(json("include" to JSONArray().put("read_*").put("get_?").put("run[!0-9]").put("exact")))
        assertTrue(include.fixed)
        for (on in listOf("read_", "read_mail", "get_a", "runx", "exact")) assertTrue(on, mcpToolEnabled(include, on))
        for (off in listOf("Read_mail", "unread_mail", "get_ab", "run1", "other")) assertEquals(off, false, mcpToolEnabled(include, off))
        val exclude = parseMcpToolFilter(json("exclude" to "delete_*"))
        assertTrue(exclude.fixed)
        assertEquals(false, mcpToolEnabled(exclude, "delete_file"))
        assertTrue(mcpToolEnabled(exclude, "read_file"))
        // An unclosed `[` is itself, and an exact list stays the phone's to change.
        assertTrue(mcpToolEnabled(parseMcpToolFilter(json("include" to "a[b.c")), "a[b.c"))
        assertEquals(false, parseMcpToolFilter(json("include" to JSONArray().put("a.b"))).fixed)
        val name = "Example tools"
        val wire = Fixture { json("servers" to JSONArray().put(json("name" to name, "tools" to json("include" to JSONArray().put("read_*"))))) }
        val client = wire.client()
        try {
            assertTrue(runCatching { NativeMcp(client).setToolEnabled(name, "read_mail", false) }.isFailure)
            assertEquals(listOf("GET"), wire.seen.map { it.method })
        } finally {
            client.closeNative()
        }
    }

    @Test fun oauthFlowParsesAuthorizationRequiredAndTerminalStates() {
        val waiting = parseMcpOAuth(json(
            "flow_id" to "flow-1",
            "server_name" to "example-oauth",
            "status" to "authorization_required",
            "authorization_url" to "https://authsvc.example.invalid/start",
        ))
        assertEquals("flow-1", waiting.flowId)
        assertEquals("example-oauth", waiting.serverName)
        assertFalse(waiting.done)

        val approved = parseMcpOAuth(json("flow_id" to "flow-1", "server_name" to "example-oauth", "status" to "approved"))
        assertTrue(approved.done)
        val failed = parseMcpOAuth(json(
            "flow_id" to "flow-2",
            "server_name" to "example-oauth",
            "status" to "error",
            "error" to "fixture-oauth-error",
        ))
        assertTrue(failed.done)
        assertEquals("fixture-oauth-error", failed.error)
    }

    @Test fun clientUsesNarrowMcpRoutesAndBodies() = runBlocking<Unit> {
        val fixture = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "GET /api/mcp/servers" -> json("servers" to JSONArray())
                "POST /api/mcp/servers" -> json("name" to "example-oauth", "url" to "https://example.com/mcp", "auth" to "oauth")
                "PUT /api/mcp/servers/example-oauth/tools" -> json("ok" to true, "name" to "example-oauth", "tools" to json("exclude" to JSONArray().put("write")))
                "POST /api/mcp/servers/example-oauth/auth" -> json("flow_id" to "flow-1", "server_name" to "example-oauth", "status" to "authorization_required")
                "GET /api/mcp/oauth/flows/flow-1" -> json("flow_id" to "flow-1", "server_name" to "example-oauth", "status" to "approved")
                "DELETE /api/mcp/oauth/flows/flow-1" -> json("ok" to true)
                "DELETE /api/mcp/servers/example-oauth" -> json("ok" to true)
                else -> error("Unexpected request " + seen.method + " " + seen.path)
            }
        }
        val client = fixture.client()
        val mcp = NativeMcp(client)
        val draft = parseMcpPaste("""{"name":"example-oauth","url":"https://example.com/mcp","auth":"oauth"}""")
        try {
            mcp.list()
            mcp.add(draft)
            mcp.setTools("example-oauth", include = null, exclude = listOf("write"))
            mcp.startOAuth("example-oauth")
            mcp.oauthFlow("flow-1")
            mcp.cancelOAuth("flow-1")
            mcp.remove("example-oauth")
        } finally {
            client.closeNative()
        }

        assertEquals(
            listOf(
                "GET /api/mcp/servers",
                "POST /api/mcp/servers",
                "PUT /api/mcp/servers/example-oauth/tools",
                "POST /api/mcp/servers/example-oauth/auth",
                "GET /api/mcp/oauth/flows/flow-1",
                "DELETE /api/mcp/oauth/flows/flow-1",
                "DELETE /api/mcp/servers/example-oauth",
            ),
            fixture.seen.map { it.method + " " + it.path },
        )
        assertTrue(fixture.seen.all { it.query["profile"] == "work" })
        val add = fixture.seen[1].body
        assertEquals("example-oauth", add?.getString("name"))
        assertEquals("https://example.com/mcp", add?.getString("url"))
        assertEquals("oauth", add?.getString("auth"))
        assertEquals("work", add?.getString("profile"))
        assertEquals(setOf("name", "url", "auth", "profile"), add?.keys()?.asSequence()?.toSet())
        val tools = fixture.seen[2].body
        assertEquals("write", tools?.getJSONArray("exclude")?.getString(0))
        assertEquals("work", tools?.getString("profile"))
        assertEquals(setOf("exclude", "profile"), tools?.keys()?.asSequence()?.toSet())
        assertEquals(0, fixture.seen[3].body?.length())
        assertNull(fixture.seen[5].body)
        assertNull(fixture.seen[6].body)
    }
}
