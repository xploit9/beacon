package dev.hermes.android.ui

import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.McpOAuthFlow
import dev.hermes.android.data.McpPendingRemovals
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class McpToolsUiTest {
    private data class Seen(val method: String, val path: String, val query: Map<String, String>, val body: JSONObject?)

    private class Fixture(private val answer: (Seen) -> JSONObject) {
        private val seen = CopyOnWriteArrayList<Seen>()

        fun client(): BeaconClient = BeaconClient(
            AuthContext(
                "https://mcp-ui-fixture.example",
                emptyList(),
                owner = "owner",
                profile = "work",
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

        fun seen(): List<Seen> = seen.toList()
    }

    private data class Load(val key: String, val path: String, val force: Boolean)

    private class Host(
        pageClient: BeaconClient,
        override val jobScope: CoroutineScope,
        private val accountClient: BeaconClient = pageClient,
        undoMillis: Long = 10,
    ) : McpToolsHost {
        private val records = MutableStateFlow<Map<String, JSONObject>>(emptyMap())
        override var client: BeaconClient? = pageClient
        override val account: BeaconClient get() = accountClient
        /** The owner left the page: its own client is gone, the account's outlives it. */
        fun leave() { client = null }
        override val data: StateFlow<Map<String, JSONObject>> get() = records
        override val mcpRemovals = McpPendingRemovals(jobScope, undoMillis)
        val loads = CopyOnWriteArrayList<Load>()
        val stores = CopyOnWriteArrayList<String>()
        val invalidations = CopyOnWriteArrayList<String>()

        fun seed(key: String, value: JSONObject) {
            records.value = records.value + (key to value)
        }

        override fun storeData(key: String, value: JSONObject) {
            stores += key
            records.value = records.value + (key to value)
        }

        override fun invalidate(scope: Scope, path: String) {
            invalidations += "$scope:$path"
        }

        override fun load(key: String, path: String, force: Boolean): Job {
            loads += Load(key, path, force)
            return Job().apply { complete() }
        }
    }

    @Test
    fun addTreatsHermesSummaryAsSuccessAndDoesNotNarrate() = runBlocking {
        val fixture = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "POST /api/mcp/servers" -> json(
                    "name" to seen.body?.getString("name"),
                    "url" to seen.body?.getString("url"),
                    "transport" to "http",
                    "enabled" to true,
                )
                else -> error("Unexpected request")
            }
        }
        val client = fixture.client()
        val host = Host(client, this)
        val ui = McpToolsUi(host, this, "native-mcp", "/api/mcp/servers", client.scope)
        try {
            ui.openAdd()
            ui.paste = """{"name":"example","url":"https://example.com/mcp","auth":"oauth"}"""
            ui.add()
            withTimeout(5_000) { while (ui.busy.isNotBlank()) delay(10) }

            assertFalse(ui.addOpen)
            assertEquals("", ui.error)
            assertEquals("", ui.message)
            assertEquals("", ui.paste)
            assertEquals("POST /api/mcp/servers", fixture.seen().single().method + " " + fixture.seen().single().path)
            assertEquals("example", fixture.seen().single().body?.getString("name"))
            assertEquals("oauth", fixture.seen().single().body?.getString("auth"))
            assertTrue(host.loads.single().let { it.key == "native-mcp" && it.path == "/api/mcp/servers" && it.force })
        } finally {
            client.closeNative()
        }
    }

    @Test
    fun toolSwitchDoesNotNarrateSaved() = runBlocking {
        val fixture = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "GET /api/mcp/servers" -> json("servers" to JSONArray().put(json(
                    "name" to "Example",
                    "tools" to json("exclude" to JSONArray()),
                )))
                "PUT /api/mcp/servers/Example/tools" -> json(
                    "ok" to true,
                    "tools" to json("exclude" to JSONArray().put("echo")),
                )
                else -> error("Unexpected request")
            }
        }
        val client = fixture.client()
        val host = Host(client, this)
        val row = json("name" to "Example", "tools" to json("exclude" to JSONArray()))
        host.seed("native-mcp", json("servers" to JSONArray().put(row)))
        val ui = McpToolsUi(host, this, "native-mcp", "/api/mcp/servers", client.scope)
        try {
            ui.setTool("Example", row, "echo", false)
            withTimeout(5_000) { while (ui.busy.isNotBlank()) delay(10) }

            assertEquals("", ui.error)
            assertEquals("", ui.message)
            assertEquals(listOf("native-mcp"), host.stores)
            assertTrue(host.invalidations.single().endsWith(":/api/mcp/servers"))
        } finally {
            client.closeNative()
        }
    }

    /** 460 M4: a delete scheduled on the page is carried out by the account's client, so leaving the page does not lose it. */
    @Test
    fun aDeleteScheduledBeforeTheOwnerLeavesStillGoesOut() = runBlocking {
        val fixture = Fixture { seen ->
            when (seen.method + " " + seen.path) {
                "DELETE /api/mcp/servers/Example" -> json("ok" to true)
                else -> error("Unexpected request")
            }
        }
        val page = fixture.client()
        val host = Host(page, this, fixture.client())
        val row = json("name" to "Example", "source" to "config")
        val ui = McpToolsUi(host, this, "native-mcp", "/api/mcp/servers", page.scope)
        try {
            host.seed("native-mcp", json("servers" to JSONArray().put(row)))
            ui.remove(row)
            host.leave()
            kotlinx.coroutines.withTimeoutOrNull(5_000) { while (host.invalidations.isEmpty()) delay(5) }
            assertTrue("the delete went out after the page was gone", fixture.seen().any { it.method == "DELETE" && it.path == "/api/mcp/servers/Example" })
            assertTrue(host.invalidations.single().endsWith(":/api/mcp/servers"))
            assertTrue("a page that is gone is not updated", host.stores.isEmpty())
        } finally {
            page.closeNative()
        }
    }

    @Test
    fun receiptsShowRemovalOnlyAndCancelledSignInIsSilent() = runBlocking {
        val client = Fixture { error("No request expected") }.client()
        val host = Host(client, this)
        val ui = McpToolsUi(host, this, "native-mcp", "/api/mcp/servers", client.scope)
        try {
            host.mcpRemovals.schedule(client.scope, "Example") { true }
            withTimeout(5_000) { while (ui.message != "Removed") delay(5) }
            assertEquals("Removed", ui.message)

            ui.openAdd()
            host.mcpRemovals.schedule(client.scope, "Other") { true }
            ui.undoRemove()
            assertEquals("", ui.message)

            ui.oauth = McpOAuthFlow("Example", "", "error")
            ui.cancelOAuth()
            assertEquals("", ui.message)
        } finally {
            client.closeNative()
        }
    }

    /** Idea 288: a stray tap outside a half-pasted server asks before it throws the words away. */
    @Test
    fun closingOverTypedWordsAsksAndKeepsThemUntilDiscard() = runBlocking {
        val client = Fixture { error("No request expected") }.client()
        val ui = McpToolsUi(Host(client, this), this, "native-mcp", "/api/mcp/servers", client.scope)
        try {
            ui.openAdd()
            ui.paste = "https://mcp.example.com"
            ui.closeAdd()
            assertTrue(ui.addOpen && ui.leaving)
            assertEquals("https://mcp.example.com", ui.paste)

            ui.discardAdd()
            assertFalse(ui.addOpen || ui.leaving)
            assertEquals("", ui.paste)

            ui.openAdd()
            ui.closeAdd()
            assertFalse("nothing typed, nothing asked", ui.addOpen || ui.leaving)
        } finally {
            client.closeNative()
        }
    }
}
