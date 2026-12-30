package dev.hermes.android.data

import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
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
    @Test fun explicitMembershipAssignDetachAndUndoDoNotMoveTheWorkspace() = runBlocking {
        val projects = JSONArray().put(json("id" to "p_first")).put(json("id" to "p_second"))
        val fake = Fake(404 to "{}") { method, params -> when (method) {
            "projects.list" -> json("projects" to projects)
            "projects.get" -> json("project" to json("id" to params.string("id")))
            "projects.for_cwd" -> json("project" to json("id" to "p_first"))
            else -> error("Unexpected request $method")
        } }
        var member: String? = "p_second"
        var revision = 1
        var staleSnapshot = false
        var writes = 0
        val c = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "work", backend = "hermes-dashboard"), null, fake) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val (status, body) = when {
                    request.url.encodedPath == "/api/auth/ws-ticket" -> 200 to json("ticket" to "fixture-ticket")
                    request.url.encodedPath.endsWith("/mutation-snapshot") -> 200 to run {
                        if (staleSnapshot) revision++
                        json("session_id" to "chat-1", "exists" to true, "runtime_revision" to revision, "runtime_generation" to 1, "project_id" to (member ?: JSONObject.NULL))
                    }
                    request.url.encodedPath == "/api/sessions/chat-1" && request.method == "PATCH" -> 200 to run {
                        writes++
                        val edit = JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8()).getJSONObject("project_membership")
                        member = when (edit.string("state")) { "auto" -> null; "detached" -> ""; else -> edit.string("project_id") }
                        revision++
                        json("project_id" to (member ?: JSONObject.NULL))
                    }
                    request.url.encodedPath == "/api/sessions/chat-1" -> 200 to json("id" to "chat-1", "profile" to "work", "cwd" to "C:/synthetic-shared", "project_id" to (member ?: JSONObject.NULL), "runtime_revision" to revision, "runtime_generation" to 1)
                    else -> 404 to json("detail" to "Not Found")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }
        try {
            val ops = NativeProjects(c)
            val scope = c.scope.session("chat-1").key
            assertEquals("p_second", ops.call("/api/projects/for-session", "GET", json("chat" to "chat-1")).getJSONObject("project").string("id"))
            val detached = ops.call("/api/projects/detach", "POST", json("id" to "p_second", "session_id" to "chat-1", "scope_key" to scope))
            assertEquals("", member)
            assertEquals("C:/synthetic-shared", detached.string("cwd"))
            val undo = detached.getJSONObject("undo").put("session_id", "chat-1").put("scope_key", scope)
            ops.call("/api/projects/undo", "POST", undo)
            assertEquals("p_second", member)
            val assigned = ops.call("/api/projects/assign", "POST", json("id" to "p_first", "session_id" to "chat-1", "scope_key" to scope))
            assertEquals("p_first", member)
            assertEquals("C:/synthetic-shared", assigned.string("cwd"))
            staleSnapshot = true
            val writesBefore = writes
            assertTrue(runCatching { ops.call("/api/projects/detach", "POST", json("id" to "p_first", "session_id" to "chat-1", "scope_key" to scope)) }.isFailure)
            assertEquals(writesBefore, writes)
        } finally { c.closeNative() }
    }

    @Test fun freshComposerProjectPicksMoveTheFolderAndMessagesKeepIt() = runBlocking {
        val home = "C:/synthetic-home"
        val travel = "C:/synthetic-work/travel"
        val research = "C:/synthetic-work/research"
        val model = HermesPicks(json(
            "p_travel" to json("id" to "p_travel", "name" to "Travel", "primary_path" to travel,
                "folders" to JSONArray().put(json("path" to travel, "is_primary" to true))),
            "p_research" to json("id" to "p_research", "name" to "Research", "primary_path" to research,
                "folders" to JSONArray().put(json("path" to research, "is_primary" to true))),
        ), home, null, 0)
        val c = hermesClient(model)
        try {
            val ops = NativeProjects(c)
            val scope = c.scope.session("chat-1").key
            suspend fun assign(body: JSONObject) = ops.call("/api/projects/assign", "POST", body.copy().put("session_id", "chat-1").put("scope_key", scope))

            val picked = assign(json("id" to "p_research", "path" to research))
            assertEquals("fresh pick moves cwd; http=${model.http} rpc=${model.rpc}", research, picked.getString("cwd"))
            assertEquals("p_research", picked.getJSONObject("project").getString("id"))
            assertEquals(research, model.cwd)
            assertNull("folder inference needs no explicit label", model.projectId)
            val back = assign(json("profile_default" to true, "path" to home))
            assertEquals(home, back.getString("cwd"))
            assertTrue(back.isNull("project"))
            assertEquals(home, model.cwd)
            assertNull(model.projectId)
            model.projectId = "p_travel"
            model.messageCount = 2
            model.revision++
            val httpBefore = model.http.size
            val rpcBefore = model.rpc.size
            val relabeled = assign(json("id" to "p_research", "path" to research))
            assertEquals("a chat with messages keeps its folder", home, relabeled.getString("cwd"))
            assertEquals("p_research", relabeled.getJSONObject("project").getString("id"))
            assertEquals(home, model.cwd)
            assertEquals("p_research", model.projectId)
            assertTrue(model.http.drop(httpBefore).any { it.startsWith("PATCH /api/sessions/chat-1") })
            assertTrue("a chat with messages is never moved", model.rpc.drop(rpcBefore).none { it == "session.mutate" })
            val detached = ops.call("/api/projects/detach", "POST", json("id" to "p_research", "session_id" to "chat-1", "scope_key" to scope))
            assertEquals("a chat with messages keeps its folder when removed", home, detached.getString("cwd"))
            assertEquals("", model.projectId)
            assertEquals(home, model.cwd)

            model.messageCount = 0
            model.projectId = "p_travel"
            model.revision++
            val explicit = assign(json("id" to "p_research", "path" to research))
            assertEquals("an empty labelled chat is moved", research, explicit.getString("cwd"))
            assertNull(model.projectId)
            assertEquals("p_research", explicit.getJSONObject("project").getString("id"))
            val explicitBack = assign(json("profile_default" to true, "path" to home))
            assertEquals(home, explicitBack.getString("cwd"))
            assertTrue(explicitBack.isNull("project"))
            assertNull(model.projectId)

            model.projectId = "p_travel"
            model.revision++
            val rpcBeforeClear = model.rpc.size
            val clearedAtHome = assign(json("profile_default" to true, "path" to home))
            assertEquals(home, clearedAtHome.getString("cwd"))
            assertTrue(clearedAtHome.isNull("project"))
            assertNull(model.projectId)
            assertTrue("an already-home label needs no folder move", model.rpc.drop(rpcBeforeClear).none { it == "session.mutate" })

            model.cwd = research
            model.projectId = "p_research"
            model.revision++
            val explicitDetached = ops.call("/api/projects/detach", "POST", json("id" to "p_research", "session_id" to "chat-1", "scope_key" to scope))
            assertEquals(home, explicitDetached.getString("cwd"))
            assertTrue(explicitDetached.getBoolean("detached"))
            assertNull(model.projectId)
            assertEquals(home, model.cwd)

        } finally { c.closeNative() }
    }

    /** The profile's own folder can lie inside a project: "No project" still ends in no project, from the chooser and from the chat's menu. */
    @Test fun noProjectHoldsWhereTheHomeFolderBelongsToAProject() = runBlocking {
        val home = "C:/synthetic-home"
        val travel = "C:/synthetic-work/travel"
        fun project(id: String, folder: String) = json("id" to id, "name" to id, "primary_path" to folder, "folders" to JSONArray().put(json("path" to folder, "is_primary" to true)))
        for (path in listOf("/api/projects/assign", "/api/projects/detach")) for (label in listOf(null, "p_travel")) {
            val model = HermesPicks(json("p_home" to project("p_home", home), "p_travel" to project("p_travel", travel)), travel, label, 0)
            val c = hermesClient(model)
            try {
                val out = NativeProjects(c).call(path, "POST", json("id" to "p_travel", "profile_default" to true, "path" to home,
                    "session_id" to "chat-1", "scope_key" to c.scope.session("chat-1").key))
                assertTrue("$path from label $label: $out", out.isNull("project") && out.isNull("undo"))
                assertEquals(home, model.cwd)
                assertEquals("$path from label $label", "", model.projectId)
            } finally { c.closeNative() }
        }
    }

    @Test fun aHarmlessRevisionChangeAfterTheWorkspaceMoveDoesNotBlockDetaching() = runBlocking {
        val home = "C:/synthetic-home"
        val travel = "C:/synthetic-work/travel"
        fun project(id: String, path: String) = json("id" to id, "folders" to JSONArray().put(json("path" to path)))
        val model = HermesPicks(json("p_home" to project("p_home", home), "p_travel" to project("p_travel", travel)), travel, "p_travel", 0)
        model.afterWorkspace = { model.revision++; model.generation++ }
        val c = hermesClient(model)
        try {
            val result = NativeProjects(c).call("/api/projects/detach", "POST",
                json("id" to "p_travel", "session_id" to "chat-1", "scope_key" to c.scope.session("chat-1").key))
            assertTrue(result.isNull("project"))
            assertEquals(home, model.cwd)
            assertEquals("", model.projectId)
        } finally { c.closeNative() }
    }

    @Test fun aRefusedDetachOnlyRevertsTheWorkspaceThatThisPhoneMoved() = runBlocking {
        val home = "C:/synthetic-home"
        val travel = "C:/synthetic-work/travel"
        fun project(id: String, path: String) =
            json("id" to id, "folders" to JSONArray().put(json("path" to path)))
        for (anotherDevice in listOf(false, true)) {
            val model = HermesPicks(json("p_home" to project("p_home", home), "p_travel" to project("p_travel", travel)), travel, "p_travel", 0)
            model.refuseMembership = {
                assertEquals(home, model.cwd)
                assertEquals("p_travel", model.projectId)
                if (anotherDevice) {
                    model.projectId = "p_home"
                    model.revision++
                }
            }
            val c = hermesClient(model)
            try {
                val refusal = runCatching { NativeProjects(c).call("/api/projects/detach", "POST",
                    json("id" to "p_travel", "session_id" to "chat-1", "scope_key" to c.scope.session("chat-1").key)) }.exceptionOrNull()
                assertEquals(409, (refusal as? ApiFailure)?.status)
                assertEquals(if (anotherDevice) home else travel, model.cwd)
                assertEquals(if (anotherDevice) "p_home" else "p_travel", model.projectId)
            } finally { c.closeNative() }
        }
    }

    @Test fun repeatingTheSamePickRepairsAnInterruptedEmptyChatMove() = runBlocking {
        val home = "C:/synthetic-home"
        val travel = "C:/synthetic-work/travel"
        fun project(id: String, path: String) = json("id" to id, "folders" to JSONArray().put(json("path" to path)))
        for (oldLabel in listOf("", "p_home")) {
            val model = HermesPicks(json("p_home" to project("p_home", home), "p_travel" to project("p_travel", travel)), home, oldLabel, 0)
            model.afterWorkspace = { model.dropFilingRead = true }
            val first = hermesClient(model)
            fun pick(c: BeaconClient) = json("id" to "p_travel", "path" to travel, "session_id" to "chat-1", "scope_key" to c.scope.session("chat-1").key)
            try {
                val failed = runCatching { NativeProjects(first).call("/api/projects/assign", "POST", pick(first)) }.exceptionOrNull()
                assertEquals(503, (failed as? ApiFailure)?.status)
                assertEquals(travel, model.cwd)
                assertEquals(oldLabel, model.projectId)
                assertFalse(model.http.any { it == "PATCH /api/sessions/chat-1" })
            } finally { first.closeNative() }
            model.dropFilingRead = false
            val reopened = hermesClient(model)
            try {
                val result = NativeProjects(reopened).call("/api/projects/assign", "POST", pick(reopened))
                assertEquals("p_travel", result.getJSONObject("project").string("id"))
                assertEquals(travel, model.cwd)
                assertNull(model.projectId)
                assertEquals(1, model.rpc.count { it == "session.mutate" })
                assertEquals(1, model.http.count { it == "PATCH /api/sessions/chat-1" })
            } finally { reopened.closeNative() }
        }
    }

    @Test fun aFreshPickRefusesAProjectWithoutALinkedFolderAndWritesNothing() = runBlocking {
        val model = HermesPicks(json("p_empty" to json("id" to "p_empty", "name" to "Empty", "folders" to JSONArray())),
            "C:/synthetic-home", null, 0)
        val c = hermesClient(model)
        try {
            val error = runCatching { NativeProjects(c).call("/api/projects/assign", "POST",
                json("id" to "p_empty", "session_id" to "chat-1", "scope_key" to c.scope.session("chat-1").key)) }.exceptionOrNull()
            assertEquals("Link a computer folder first.", error?.message)
            assertEquals("C:/synthetic-home", model.cwd)
            assertNull(model.projectId)
            assertTrue(model.http.none { it.startsWith("PATCH ") })
            assertTrue(model.rpc.none { it == "session.mutate" })
        } finally { c.closeNative() }
    }
    @Test fun projectTreeKeepsHermesCountsByProjectId() = runBlocking {
        val fake = Fake(404 to "{}") { method, _ ->
            assertEquals("projects.tree", method)
            json("projects" to JSONArray().put(json("id" to "p_parent", "sessionCount" to 1, "lastActive" to 100, "previewSessions" to JSONArray().put(json("title" to "Synthetic preview"))))
                .put(json("id" to "p_child", "sessionCount" to 3, "lastActive" to 200)))
        }
        val c = client(fake)
        try {
            val result = NativeProjects(c).call("/api/projects/tree", "GET", json()).getJSONObject("projects")
            assertEquals(1, result.getJSONObject("p_parent").getInt("sessionCount"))
            assertFalse(result.getJSONObject("p_parent").has("previewSessions"))
            assertEquals(3, result.getJSONObject("p_child").getInt("sessionCount"))
        } finally { c.closeNative() }
    }
    private class Fake(@Volatile var session: Pair<Int, String>, val canonical: Boolean = false, val rpc: (String, JSONObject) -> JSONObject) : WebSocket.Factory {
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
                    val error = result.opt("error") as? JSONObject
                    listener.onMessage(this, (if (error != null) json("jsonrpc" to "2.0", "id" to frame.getString("id"), "error" to error)
                        else json("jsonrpc" to "2.0", "id" to frame.getString("id"), "result" to result)).toString())
                    return true
                }
            }
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            listener.onMessage(socket, json("jsonrpc" to "2.0", "method" to "event", "params" to
                json("type" to "gateway.ready", "payload" to json("session_authority" to canonical))).toString())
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

    /** One Hermes v1.1.0 chat row: label and folder are separate, for_cwd reads the folder, and a label wins over it when present. */
    private class HermesPicks(val projects: JSONObject, var cwd: String, var projectId: String?, var messageCount: Int) {
        val existingFolders = CopyOnWriteArrayList(listOf("C:/synthetic-home") + projects.keys().asSequence().flatMap { key ->
            projects.getJSONObject(key).rows("folders").map { it.string("path") }.asSequence()
        }.toList())
        var revision = 3
        var generation = 5
        var refuseMembership: (() -> Unit)? = null
        var afterWorkspace: (() -> Unit)? = null
        @Volatile var dropFilingRead = false
        val http = CopyOnWriteArrayList<String>()
        val rpc = CopyOnWriteArrayList<String>()
        private fun projectRows() = JSONArray(projects.keys().asSequence().map { JSONObject(projects.getJSONObject(it).toString()) }.toList())
        @Synchronized fun session(profile: String = "work") = json("id" to "chat-1", "session_id" to "chat-1", "stored_session_id" to "chat-1",
            "profile" to profile, "profile_name" to profile, "cwd" to cwd, "project_id" to (projectId ?: JSONObject.NULL),
            "message_count" to messageCount, "runtime_revision" to revision, "runtime_generation" to generation)
        @Synchronized fun snapshot() = json("session_id" to "chat-1", "exists" to true, "runtime_revision" to revision,
            "runtime_generation" to generation, "project_id" to (projectId ?: JSONObject.NULL))
        @Synchronized fun patch(body: JSONObject): JSONObject {
            check(body.getString("request_id").isNotBlank() && body.getLong("expected_revision") == revision.toLong() &&
                body.getLong("expected_generation") == generation.toLong())
            val edit = body.getJSONObject("project_membership")
            if (edit.getString("state") == "detached" && messageCount == 0 && "p_home" in projects.keys().asSequence())
                assertEquals("empty chat must reach home before detaching", "C:/synthetic-home", cwd)
            projectId = when (edit.getString("state")) {
                "auto" -> null
                "detached" -> ""
                "assigned" -> edit.getString("project_id")
                else -> error("Bad membership state")
            }
            revision++
            return json("ok" to true, "session_id" to "chat-1", "project_id" to (projectId ?: JSONObject.NULL), "project_membership" to edit)
        }
        @Synchronized fun file(path: String): JSONObject? = if (path in existingFolders) json("path" to path) else null
        @Synchronized fun rpc(method: String, params: JSONObject): JSONObject = when (method) {
            "projects.list" -> json("projects" to projectRows())
            "projects.get" -> json("project" to JSONObject(projects.getJSONObject(params.getString("id")).toString()))
            "projects.for_cwd" -> {
                val path = params.string("cwd").ifBlank { "C:/synthetic-home" }
                val owner = projects.keys().asSequence().map { projects.getJSONObject(it) }.filter { row ->
                    row.rows("folders").any { folder -> val pathOf = folder.string("path").trimEnd('/'); path == pathOf || path.startsWith("$pathOf/") }
                }.maxByOrNull { row -> row.rows("folders").maxOfOrNull { it.string("path").trimEnd('/').length } ?: 0 }
                json("cwd" to path, "project" to (owner?.let { JSONObject(it.toString()) } ?: JSONObject.NULL))
            }
            "session.resume" -> {
                check(params.string("session_id") == "chat-1")
                session().put("revision", revision).put("execution_generation", generation)
                    .put("info", json("cwd" to cwd, "profile_name" to "work", "project_id" to (projectId ?: JSONObject.NULL)))
            }
            "session.mutate" -> {
                if (params.getLong("expected_revision") != revision.toLong()) return json("error" to json("code" to 4001, "message" to "revision_conflict"))
                if (params.getLong("expected_generation") != generation.toLong()) return json("error" to json("code" to 4001, "message" to "stale_generation"))
                check(params.string("session_id") == "chat-1" && params.string("operation") == "workspace" && params.string("request_id").isNotBlank())
                cwd = params.getJSONObject("payload").getString("cwd")
                revision++
                json("session_id" to "chat-1", "operation" to "workspace", "revision" to revision, "execution_generation" to generation, "cwd" to cwd)
                    .also { afterWorkspace?.invoke() }
            }
            else -> error("Unexpected request $method")
        }
    }

    private fun hermesClient(model: HermesPicks): BeaconClient {
        val fake = Fake(404 to "{}", canonical = true) { method, params ->
            model.rpc += method
            model.rpc(method, params)
        }
        return BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "work", backend = "hermes-dashboard"), null, fake) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                val (status, body) = if (path == "/api/auth/ws-ticket") 200 to json("ticket" to "fixture-ticket") else {
                    model.http += "${request.method} $path"
                    when {
                        path == "/api/sessions/chat-1" && request.method == "GET" ->
                            if (model.dropFilingRead) 503 to json("detail" to "synthetic read loss") else 200 to model.session()
                        path == "/api/sessions/chat-1/mutation-snapshot" && request.method == "GET" -> 200 to model.snapshot()
                        path == "/api/sessions/chat-1" && request.method == "PATCH" -> model.refuseMembership?.let {
                            it()
                            409 to json("detail" to "revision_conflict")
                        } ?: (200 to model.patch(JSONObject(okio.Buffer().also { request.body!!.writeTo(it) }.readUtf8())))
                        path == "/api/files" -> model.file(request.url.queryParameter("path").orEmpty())?.let { 200 to it }
                            ?: (404 to json("detail" to "Not Found"))
                        else -> 404 to json("detail" to "Not Found")
                    }
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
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

    /**
     * 369: an update carries the icon and the colour to Hermes (`projects.update` reads both, `tui_gateway/methods_projects.py:79`), and
     * "" clears one (`hermes_cli/projects_db.py:301-313` stores NULL). Before this the route sent the name and the description alone, so
     * the pick snapped back to the old look once Hermes answered (Root review, 15 Dec).
     */
    @Test fun anUpdateCarriesTheProjectsIconAndColour() = runBlocking {
        val sent = CopyOnWriteArrayList<JSONObject>()
        val fake = Fake(404 to "{}") { method, params ->
            if (method == "projects.update") sent += JSONObject(params.toString())
            json("project" to json("id" to "p_1", "name" to "Research", "description" to ""))
        }
        val c = client(fake)
        try {
            fun update(body: JSONObject) = runBlocking { NativeProjects(c).call("/api/projects/update", "POST", body) }
            update(json("id" to "p_1", "name" to "Research", "description" to "", "icon" to "rocket", "color" to "hsl(200 68% 58%)"))
            assertEquals("Research", sent.single().getString("name"))
            assertEquals("rocket", sent.single().getString("icon"))
            assertEquals("hsl(200 68% 58%)", sent.single().getString("color"))
            // Un-picking is an empty string, which is how Hermes clears the field.
            update(json("id" to "p_1", "name" to "Research", "description" to "", "icon" to "", "color" to ""))
            assertEquals("", sent.last().getString("icon"))
            assertEquals("", sent.last().getString("color"))
            // A body that names neither leaves both untouched, so a caller that never had them keeps Hermes' own.
            update(json("id" to "p_1", "name" to "Research", "description" to ""))
            assertFalse(sent.last().has("icon"))
            assertFalse(sent.last().has("color"))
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
