package dev.hermes.android.data

import dev.hermes.android.core.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

private val projectCreation = Mutex()
internal val PROJECT_MEMBERSHIP_ACTIONS = setOf("/api/projects/assign", "/api/projects/detach", "/api/projects/undo")
internal fun projectMembershipKey(scope: Scope): String = "${scope.key}|/api/projects/change"

/** Native project records own membership and explicit exclusions; folders remain native. */
internal class NativeProjects(private val client: BeaconClient) {
    private suspend fun folder(path: String): String {
        require(path.isNotBlank() && path.length <= 4096 && path.none { it.isISOControl() }) { "Choose a folder on the computer" }
        return client.nativeGet("/api/files", mapOf("path" to path), maxBytes = 4 * 1024 * 1024).getString("path")
    }
    private data class Filing(val cwd: String, val project: JSONObject?)

    private suspend fun projectAt(cwd: String): JSONObject? = if (cwd.isBlank()) null
        else client.nativeRpc("projects.for_cwd", json("cwd" to cwd)).optJSONObject("project")

    /** Read membership from the stored session, which is also what the Projects page lists. */
    private suspend fun filing(stored: String): Filing? {
        require(stored.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}"))) { "Choose a conversation" }
        val row = try { client.nativeGet("/api/sessions/$stored", mapOf("profile" to client.auth.profile)) }
            catch (e: ApiFailure) { if (e.status == 404) return null else throw e }
        require(sessionRowId(row) == stored && row.string("profile", client.auth.profile) == client.auth.profile) { "Choose a conversation" }
        val cwd = row.string("cwd")
        return Filing(cwd, projectAt(cwd))
    }

    private suspend fun move(stored: String, before: Filing?, target: String, projectId: String, legacyStoreMove: Boolean, expectedCwd: String? = null): JSONObject {
        val canonical = client.nativeSessionAuthority()
        require(expectedCwd == null || canonical) { "Workspace change was not confirmed." }
        val moved = if (!canonical && legacyStoreMove) {
            client.nativeRpc("session.workspace.move", json("session_key" to stored, "cwd" to target))
        } else {
            val binding = client.nativeSession(stored)
            require(binding.storedSessionId == stored) { "Choose a conversation" }
            if (!canonical && before == null) {
                val reserved = client.nativeRequest("/api/plugins/beacon/mobile/sessions/$stored/reserve", "POST", JSONObject())
                require(reserved.optBoolean("reserved") && reserved.string("stored_session_id") == stored && reserved.string("profile") == client.scope.profile) {
                    "The conversation could not be retained. Reopen Projects."
                }
            }
            val lease = client.nativeTurnLease(stored, binding.runtimeSessionId)
            require(lease.authority == canonical) { "Workspace change was not confirmed." }
            NativeOperations(client).setNativeWorkspace(lease, target, expectedCwd)
        }
        val confirmed = filing(stored)
        require(confirmed != null && sameNativeFolder(confirmed.cwd, target) && confirmed.project?.string("id").orEmpty() == projectId) {
            "The conversation folder was not confirmed. Refresh before retrying."
        }
        val undo = before?.takeIf { canonical && it.cwd.isNotBlank() && !sameNativeFolder(it.cwd, confirmed.cwd) }?.let {
            json("cwd" to it.cwd, "project" to it.project, "expected_cwd" to confirmed.cwd, "expected_project_id" to projectId)
        }
        return moved.put("session_id", stored).put("cwd", confirmed.cwd).put("project", confirmed.project ?: JSONObject.NULL).put("undo", undo ?: JSONObject.NULL)
    }
    /**
     * Hermes' own projects.create never refuses a taken slug: projects_db._unique_slug quietly files a second project as "<slug>-2". So the project of one
     * request (slug phone-<request id>) is found in projects.list (archived ones included) before it is made, and the two steps are one unit: a double tap
     * waits for the first and gets that project back.
     */
    private suspend fun createOnce(request: String, name: String, description: String): JSONObject = projectCreation.withLock {
        val slug = "phone-$request"
        val projects = client.nativeRpc("projects.list").optJSONArray("projects") ?: error("Native project listing unavailable")
        for (index in 0 until projects.length()) {
            val project = projects.optJSONObject(index) ?: continue
            if (project.string("slug") != slug) continue
            require(project.string("name") == name && project.string("description") == description) { "This project already exists. Refresh to edit it; your draft is kept." }
            return@withLock json("project" to project)
        }
        client.nativeRpc("projects.create", json("name" to name, "description" to description, "slug" to slug))
    }
    suspend fun call(path: String, method: String, data: JSONObject): JSONObject {
        val id = data.string("id")
        fun identity(): JSONObject { require(id.matches(Regex("p_[A-Za-z0-9_-]{1,100}"))) { "Choose a saved project" }; return json("id" to id) }
        fun description(): String = data.string("description").also { require(it.length <= 2000) { "Keep the description under 2,000 characters. Your draft is kept." } }
        fun name(): String = data.string("name").trim().also { require(it.isNotEmpty() && it.length <= 120 && it.none(Char::isISOControl)) { "Enter a project name of up to 120 characters" } }
        fun changedSession(): String = data.string("session_id").also {
            require(method == "POST" && it.isNotBlank() && data.string("scope_key") == client.scope.session(it).key) { "Reopen Projects in the original conversation" }
        }
        when (path) {
            "/api/projects" -> {
                require(method == "GET")
                return client.nativeRpc("projects.list")
            }
            "/api/projects/detail" -> {
                require(method == "GET")
                val project = client.nativeRpc("projects.get", identity()).getJSONObject("project")
                val tree = client.nativeRpc("projects.project_sessions", json("project_id" to id, "session_limit" to 200))
                return json("project" to project, "tree" to tree.optJSONObject("project"))
            }
            "/api/projects/create" -> {
                require(method == "POST")
                val request = data.string("request_id")
                require(runCatching { java.util.UUID.fromString(request).toString() == request }.getOrDefault(false)) { "Reopen New project before saving" }
                return createOnce(request, name(), description())
            }
            "/api/projects/update" -> {
                require(method == "POST")
                return client.nativeRpc("projects.update", identity().put("name", name()).put("description", description()))
            }
            "/api/projects/delete" -> {
                require(method == "POST")
                val result = client.nativeRpc("projects.delete", identity())
                require(nativeProjectRemovalConfirmed(result, id)) { "Project removal was not confirmed. Refresh before retrying." }
                return result
            }
            "/api/projects/folders/add", "/api/projects/folders/remove", "/api/projects/folders/primary" -> {
                require(method == "POST")
                val operation = path.substringAfterLast('/')
                val project = client.nativeRpc("projects.get", identity()).getJSONObject("project")
                val selected = data.string("path")
                val params = identity().put("path", if (operation == "add") folder(selected) else selected)
                if (operation != "add") require(project.rows("folders").any { it.string("path") == selected }) { "This folder is no longer linked. Refresh the project." }
                return client.nativeRpc("projects." + when (operation) { "add" -> "add_folder"; "remove" -> "remove_folder"; else -> "set_primary" }, params)
            }
            "/api/projects/for-session" -> {
                require(method == "GET")
                val stored = data.string("chat")
                val project = filing(stored)?.project
                return json("session_id" to stored, "project" to (project ?: JSONObject.NULL))
            }
            "/api/projects/detach" -> {
                val stored = changedSession()
                val before = filing(stored)
                require(before?.project?.string("id") == identity().string("id")) { "This chat is no longer in that project. Refresh and try again." }
                // Hermes files a chat under the project that owns its folder; moving it to the profile's own folder takes it out.
                val home = client.nativeRpc("projects.for_cwd")
                require(home.string("cwd").isNotBlank() && home.optJSONObject("project") == null) { "Hermes has no folder outside a project to move this chat to." }
                return move(stored, before, home.string("cwd"), "", legacyStoreMove = true).put("detached", true)
            }
            "/api/projects/assign" -> {
                val stored = changedSession()
                val before = filing(stored)
                var project = client.nativeRpc("projects.get", identity()).getJSONObject("project")
                require(!project.optBoolean("archived")) { "Choose an active project" }
                var selected = data.string("path").ifBlank { project.string("primary_path") }
                if (data.optBoolean("link") && selected.isNotBlank() && project.rows("folders").none { it.string("path") == selected }) {
                    // A project made on the phone starts without a folder: link the chosen one, then file the chat there.
                    val wanted = folder(selected)
                    // Hermes gives a folder two projects list to the older one, so a taken folder is refused before it is linked.
                    val holder = projectAt(wanted)
                    require(holder == null || holder.string("id") == id || holder.rows("folders").none { sameNativeFolder(it.string("path"), wanted) }) { "That folder already belongs to another project." }
                    project = client.nativeRpc("projects.add_folder", identity().put("path", wanted)).getJSONObject("project")
                    selected = linkedFolderPath(project, wanted) ?: wanted
                }
                require(selected.isNotBlank() && project.rows("folders").any { it.string("path") == selected }) { "Link a PC folder to this project first" }
                val target = folder(selected)
                val owning = projectAt(target)
                require(owning?.string("id") == id) { "That folder already belongs to another project." }
                return move(stored, before, target, id, legacyStoreMove = false)
            }
            "/api/projects/undo" -> {
                val stored = changedSession()
                val before = filing(stored)
                require(before != null && sameNativeFolder(before.cwd, data.string("expected_cwd")) &&
                    before.project?.string("id").orEmpty() == data.string("expected_project_id")) { "The chat moved again." }
                val target = folder(data.string("cwd"))
                val projectId = data.optJSONObject("project")?.string("id").orEmpty()
                require(projectAt(target)?.string("id").orEmpty() == projectId) { "The project changed." }
                return move(stored, before, target, projectId, legacyStoreMove = true, expectedCwd = before.cwd)
            }
            else -> error("Unknown native project operation")
        }
    }
}
internal fun sameNativeFolder(first: String, second: String): Boolean {
    fun normalized(path: String) = path.replace('\\', '/').trimEnd('/').let { if (it.matches(Regex("^[A-Za-z]:.*")) || it.startsWith("//")) it.lowercase(java.util.Locale.ROOT) else it }
    return first.isNotBlank() && second.isNotBlank() && normalized(first) == normalized(second)
}

/** The path Hermes stored for a folder just linked as [wanted]; null when [project] does not list it. */
internal fun linkedFolderPath(project: JSONObject, wanted: String): String? =
    project.rows("folders").map { it.string("path") }.firstOrNull { sameNativeFolder(it, wanted) }

internal fun nativeProjectRemovalConfirmed(result: JSONObject, id: String): Boolean {
    val rows = result.optJSONArray("projects") ?: return false
    return (0 until rows.length()).all { index ->
        val row = rows.optJSONObject(index)
        row != null && row.string("id").isNotBlank() && row.string("id") != id
    }
}
