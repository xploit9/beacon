package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.string
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** A chat's project, as Hermes files it by folder. Every response is a SYNTHETIC FIXTURE: HTTP by an interceptor, RPC by a fake socket. */
class NativeProjectsTest {
    private class Fake(@Volatile var session: Pair<Int, String>, val rpc: (String, JSONObject) -> JSONObject) : WebSocket.Factory {
        val methods = CopyOnWriteArrayList<String>()
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun send(bytes: ByteString) = false
                override fun close(code: Int, reason: String?) = true
                override fun cancel() = Unit
                override fun send(text: String): Boolean {
                    val frame = JSONObject(text)
                    val method = frame.getString("method"); methods += method
                    val result = if (method == "client.capabilities") json() else rpc(method, frame.optJSONObject("params") ?: json())
                    listener.onMessage(this, json("jsonrpc" to "2.0", "id" to frame.getString("id"), "result" to result).toString())
                    return true
                }
            }
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            listener.onMessage(socket, json("jsonrpc" to "2.0", "method" to "event", "params" to
                json("type" to "gateway.ready", "payload" to json("session_authority" to false))).toString())
            return socket
        }
    }

    private fun client(fake: Fake) = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "work", backend = "hermes-dashboard"), null, fake) { builder ->
        builder.addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            val (code, body) = when {
                path == "/api/auth/ws-ticket" -> 200 to json("ticket" to "fixture-ticket").toString()
                path.startsWith("/api/sessions/") -> fake.session
                path == "/api/files" -> 200 to json("path" to chain.request().url.queryParameter("path")).toString()
                else -> 404 to json("detail" to "Not Found").toString()
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("Fixture").body(body.toResponseBody("application/json".toMediaType())).build()
        }
    }

    private fun forSession(code: Int, body: String = json("detail" to "x").toString()): Result<JSONObject> {
        val fake = Fake(code to body) { _, _ -> json("project" to JSONObject.NULL) }
        val c = client(fake)
        return try { runCatching { runBlocking { NativeProjects(c).call("/api/projects/for-session", "GET", json("chat" to "chat-1")) } } } finally { c.closeNative() }
    }

    @Test fun aChatHermesHasNotSavedIsInNoProject() {
        assertTrue(forSession(404).getOrThrow().isNull("project"))
        // Only "not saved yet" means no project: a sign-in end or a server fault still fails the read.
        assertEquals(401, (forSession(401).exceptionOrNull() as? ApiFailure)?.status)
        assertEquals(500, (forSession(500).exceptionOrNull() as? ApiFailure)?.status)
    }

    @Test fun aFolderAnotherProjectHasIsRefusedBeforeItIsLinked() {
        val other = json("id" to "p_other", "name" to "Other", "folders" to JSONArray().put(json("path" to "C:/work/shared")))
        val fake = Fake(200 to json("id" to "chat-1", "cwd" to "C:/home").toString()) { method, _ ->
            when (method) {
                "projects.get" -> json("project" to json("id" to "p_new", "name" to "New", "folders" to JSONArray()))
                "projects.for_cwd" -> json("project" to other)
                else -> json()
            }
        }
        val c = client(fake)
        try {
            val error = runCatching { runBlocking {
                NativeProjects(c).call("/api/projects/assign", "POST", json("id" to "p_new", "session_id" to "chat-1", "scope_key" to c.scope.session("chat-1").key, "path" to "C:/work/shared", "link" to true))
            } }.exceptionOrNull()
            assertEquals("That folder already belongs to another project.", error?.message)
            assertFalse("Nothing is linked when the folder is taken", "projects.add_folder" in fake.methods)
        } finally { c.closeNative() }
    }

    @Test fun canonicalAuthorityPersistsBothDirectionsThroughItsWorkspaceMutation() = runBlocking {
        val home = "C:/synthetic-home"
        val work = "C:/synthetic-work/project"
        val project = json("id" to "p_project", "name" to "Project", "primary_path" to work,
            "folders" to JSONArray().put(json("path" to work)))
        val wire = NativeOperationsTest.Fixture(canonical = true)
        var cwd = home
        var revision = 4
        wire.onRpc = { method, params -> when (method) {
            "projects.get" -> json("project" to project)
            "projects.for_cwd" -> params.string("cwd", home).let { json("cwd" to it, "project" to (project.takeIf { _ -> it == work } ?: JSONObject.NULL)) }
            "session.cwd.set", "session.workspace.move" -> json("error" to json("code" to -32601, "message" to "method_not_found"))
            "session.resume" -> json("session_id" to "stored-a", "stored_session_id" to "stored-a", "revision" to revision,
                "execution_generation" to 7, "info" to json("profile_name" to "default", "cwd" to cwd))
            "session.mutate" -> {
                assertEquals("workspace", params.getString("operation"))
                assertEquals("stored-a", params.getString("session_id"))
                assertEquals(revision, params.getInt("expected_revision"))
                assertEquals(7, params.getInt("expected_generation"))
                cwd = params.getJSONObject("payload").getString("cwd")
                json("session_id" to "stored-a", "operation" to "workspace", "revision" to ++revision, "execution_generation" to 7, "cwd" to cwd)
            }
            else -> null
        } }
        val c = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null, wire) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val (status, response) = when (request.url.encodedPath) {
                    "/api/auth/ws-ticket" -> 200 to json("ticket" to "fixture-ticket")
                    "/api/files" -> 200 to json("path" to request.url.queryParameter("path"))
                    "/api/sessions/stored-a" -> 200 to json("id" to "stored-a", "cwd" to cwd, "profile" to "default")
                    "/api/plugins/beacon/mobile/sessions/stored-a/reserve" -> 200 to json("reserved" to true, "stored_session_id" to "stored-a", "profile" to "default")
                    else -> 404 to json("detail" to "Not Found")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                    .body(response.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val move = json("id" to "p_project", "session_id" to "stored-a", "scope_key" to c.scope.session("stored-a").key)
            val assigned = c.call("/api/projects/assign", method = "POST", data = move)
            assertEquals("p_project", assigned.getJSONObject("project").getString("id"))
            assertEquals(home, assigned.getJSONObject("undo").getString("cwd"))
            assertEquals(work, assigned.getJSONObject("undo").getString("expected_cwd"))
            assertEquals(work, cwd)
            val detached = c.call("/api/projects/detach", method = "POST", data = move)
            assertTrue(detached.getBoolean("detached"))
            assertEquals(home, cwd)
            val undo = detached.getJSONObject("undo").put("session_id", "stored-a").put("scope_key", c.scope.session("stored-a").key)
            val restored = c.call("/api/projects/undo", method = "POST", data = undo)
            assertEquals("p_project", restored.getJSONObject("project").getString("id"))
            assertEquals(work, cwd)
            assertEquals(3, wire.methods.count { it == "session.mutate" })
            assertFalse(wire.methods.any { it in setOf("session.cwd.set", "session.workspace.move") })
        } finally { c.closeNative(); wire.client.closeNative() }
    }

    @Test fun legacyDetachConfirmsTheMoveWithoutOfferingUndo() = runBlocking {
        val home = "C:/synthetic-home"
        val work = "C:/synthetic-work/project"
        val project = json("id" to "p_project")
        fun session(cwd: String) = 200 to json("id" to "chat-1", "profile" to "work", "cwd" to cwd).toString()
        lateinit var fake: Fake
        fake = Fake(session(work)) { method, params -> when (method) {
            "projects.for_cwd" -> params.string("cwd", home).let { json("cwd" to it, "project" to (project.takeIf { _ -> it == work } ?: JSONObject.NULL)) }
            "session.workspace.move" -> {
                fake.session = session(params.getString("cwd"))
                json("session_id" to "chat-1", "cwd" to home)
            }
            else -> error("Unexpected project request $method")
        } }
        val c = client(fake)
        try {
            val detached = NativeProjects(c).call("/api/projects/detach", "POST", json("id" to "p_project",
                "session_id" to "chat-1", "scope_key" to c.scope.session("chat-1").key))
            assertTrue(detached.getBoolean("detached"))
            assertEquals(home, detached.getString("cwd"))
            assertTrue("The legacy move offers no Undo", detached.isNull("undo"))
        } finally { c.closeNative() }
    }

    @Test fun aStaleLegacyUndoCannotOverwriteTheDesktopsMoveBetweenReadAndWrite() = runBlocking {
        val home = "C:/synthetic-home"
        val work = "C:/synthetic-work/project"
        val desktop = "C:/synthetic-desktop"
        val project = json("id" to "p_project")
        fun session(cwd: String) = 200 to json("id" to "chat-1", "profile" to "work", "cwd" to cwd).toString()
        var movedOnDesktop = false
        lateinit var fake: Fake
        fake = Fake(session(home)) { method, params -> when (method) {
            "projects.for_cwd" -> {
                val path = params.getString("cwd")
                // The target lookup follows the read that accepted the old folder as the expected one.
                if (path == work && !movedOnDesktop) {
                    fake.session = session(desktop)
                    movedOnDesktop = true
                }
                json("project" to (project.takeIf { path == work } ?: JSONObject.NULL))
            }
            "session.workspace.move" -> {
                fake.session = session(params.getString("cwd"))
                json("session_id" to "chat-1")
            }
            else -> error("Unexpected project request $method")
        } }
        val c = client(fake)
        try {
            val outcome = runCatching {
                NativeProjects(c).call("/api/projects/undo", "POST", json("session_id" to "chat-1", "scope_key" to c.scope.session("chat-1").key,
                    "expected_cwd" to home, "expected_project_id" to "", "cwd" to work, "project" to project))
            }
            assertTrue(movedOnDesktop)
            assertEquals("The desktop still owns the chat's folder", desktop, JSONObject(fake.session.second).getString("cwd"))
            assertFalse("No unguarded legacy write is sent", "session.workspace.move" in fake.methods)
            assertTrue(outcome.isFailure)
        } finally { c.closeNative() }
    }

    /** Hermes' own projects.create never refuses a taken slug: projects_db._unique_slug quietly files a second project as "<slug>-2". */
    private class Store {
        val projects = java.util.Collections.synchronizedList(mutableListOf<JSONObject>())
        val creates = java.util.concurrent.atomic.AtomicInteger()
        fun rpc(method: String, params: JSONObject): JSONObject = when (method) {
            "projects.list" -> { val seen = JSONArray(synchronized(projects) { projects.map { it.toString() }.map(::JSONObject) }); Thread.sleep(40); json("projects" to seen) }
            "projects.create" -> {
                creates.incrementAndGet()
                var slug = params.getString("slug"); var n = 1
                while (synchronized(projects) { projects.any { it.getString("slug") == slug } }) slug = params.getString("slug") + "-" + (++n)
                val project = json("id" to "p_" + creates.get(), "slug" to slug, "name" to params.getString("name"), "description" to params.optString("description"), "folders" to JSONArray())
                projects += project
                json("project" to project)
            }
            else -> json()
        }
    }
    private val request = "11111111-2222-4333-8444-555555555555"
    private fun create(c: BeaconClient, name: String = "Research", description: String = "") =
        runBlocking { NativeProjects(c).call("/api/projects/create", "POST", json("request_id" to request, "name" to name, "description" to description)) }

    @Test fun createListsThenCreatesNativelyWithTheRequestSlugAndNeverAsksThePlugin() {
        val store = Store()
        val fake = Fake(404 to "{}") { method, params -> store.rpc(method, params) }
        val c = client(fake)
        try {
            val result = create(c, "  Research  ", "Notes")
            assertEquals("phone-$request", result.getJSONObject("project").getString("slug"))
            assertEquals("Research", result.getJSONObject("project").getString("name"))
            assertEquals(listOf("projects.list", "projects.create"), fake.methods.filter { it.startsWith("projects.") })
        } finally { c.closeNative() }
    }

    @Test fun aRepeatedRequestReturnsTheProjectThatAlreadyHasItsSlugWithoutCreatingAnother() {
        val store = Store()
        val fake = Fake(404 to "{}") { method, params -> store.rpc(method, params) }
        val c = client(fake)
        try {
            val first = create(c).getJSONObject("project")
            val again = create(c).getJSONObject("project")
            assertEquals(first.getString("id"), again.getString("id"))
            assertEquals(1, store.creates.get())
            val changed = runCatching { create(c, "Changed after an uncertain save") }.exceptionOrNull()
            assertEquals("This project already exists. Refresh to edit it; your draft is kept.", changed?.message)
            assertEquals(1, store.creates.get())
        } finally { c.closeNative() }
    }

    @Test fun aDoubleTapCreatesOneProject() {
        val store = Store()
        val fake = Fake(404 to "{}") { method, params -> store.rpc(method, params) }
        val c = client(fake)
        try {
            val results = runBlocking { listOf(async(Dispatchers.IO) { create(c) }, async(Dispatchers.IO) { create(c) }).map { it.await() } }
            assertEquals(1, store.creates.get())
            assertEquals(1, store.projects.size)
            assertEquals(results[0].getJSONObject("project").getString("id"), results[1].getJSONObject("project").getString("id"))
        } finally { c.closeNative() }
    }

    @Test fun anUnreadableProjectListStopsTheCreateInsteadOfGuessing() {
        val fake = Fake(404 to "{}") { method, _ -> if (method == "projects.list") json("projects" to JSONObject.NULL) else json("project" to json("id" to "p_x")) }
        val c = client(fake)
        try {
            assertTrue(runCatching { create(c) }.isFailure)
            assertFalse("projects.create" in fake.methods)
        } finally { c.closeNative() }
    }
}
