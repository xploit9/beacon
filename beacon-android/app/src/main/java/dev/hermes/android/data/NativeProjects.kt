package dev.hermes.android.data

import dev.hermes.android.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
    private data class Filing(val cwd: String, val project: JSONObject?, val membershipKnown: Boolean, val membership: String?, val revision: Long?, val generation: Long?,
                              val fresh: Boolean)
    private class Change(val result: JSONObject, val confirmed: Filing)

    private suspend fun projectAt(cwd: String): JSONObject? = if (cwd.isBlank()) null
        else client.nativeRpc("projects.for_cwd", json("cwd" to cwd)).optJSONObject("project")

    /** Read membership from the stored session, which is also what the Projects page lists. */
    private suspend fun filing(stored: String): Filing? {
        require(stored.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,255}"))) { "Choose a conversation" }
        val row = try { client.nativeGet("/api/sessions/$stored", mapOf("profile" to client.auth.profile)) }
            catch (e: ApiFailure) { if (e.status == 404) return null else throw e }
        require(sessionRowId(row) == stored && row.string("profile", client.auth.profile) == client.auth.profile) { "Choose a conversation" }
        val cwd = row.string("cwd")
        require(!row.has("project_id") || row.isNull("project_id") || row.opt("project_id") is String) { "Refresh Projects first." }
        val membership = row.opt("project_id") as? String
        val explicit = membership?.takeIf(String::isNotBlank)?.let { id ->
            client.nativeRpc("projects.list").rows("projects").firstOrNull { it.string("id") == id && !it.optBoolean("archived") }
        }
        return Filing(cwd, if (membership == "") null else explicit ?: projectAt(cwd), row.has("project_id"), membership,
            (row.opt("runtime_revision") as? Number)?.toLong(), (row.opt("runtime_generation") as? Number)?.toLong(),
            row.has("message_count") && (row.opt("message_count") as? Number)?.toLong() == 0L)
    }

    private suspend fun setMembership(stored: String, before: Filing, target: String?): JSONObject {
        require(before.membershipKnown) { "Refresh Projects first." }
        val snapshot = client.nativeGet("/api/sessions/$stored/mutation-snapshot", mapOf("profile" to client.auth.profile))
        require(snapshot.string("session_id") == stored && snapshot.has("project_id") && (snapshot.opt("project_id") as? String) == before.membership &&
            before.revision != null && before.generation != null && (snapshot.opt("runtime_revision") as? Number)?.toLong() == before.revision &&
            (snapshot.opt("runtime_generation") as? Number)?.toLong() == before.generation) { "The chat moved again." }
        val membership = when {
            target == null -> json("state" to "auto")
            target.isBlank() -> json("state" to "detached")
            else -> json("state" to "assigned", "project_id" to target)
        }
        val body = pinMutationIdentity(snapshot, java.util.UUID.randomUUID().toString()).put("project_membership", membership).put("profile", client.auth.profile)
        val result = client.nativeRequest("/api/sessions/$stored", "PATCH", body)
        require(result.has("project_id") || result.has("project_membership")) { "Couldn't confirm the folder. Try again." }
        val confirmed = filing(stored) ?: error("Couldn't confirm the folder. Try again.")
        require(confirmed.membershipKnown && confirmed.membership == target &&
            (target.isNullOrBlank() || confirmed.project?.string("id") == target)) { "Couldn't confirm the folder. Try again." }
        val undo = json("membership" to (before.membership ?: JSONObject.NULL), "expected_membership" to (target ?: JSONObject.NULL),
            "cwd" to before.cwd, "expected_cwd" to confirmed.cwd, "project" to (before.project ?: JSONObject.NULL),
            "expected_project_id" to confirmed.project?.string("id").orEmpty())
        return result.put("session_id", stored).put("cwd", confirmed.cwd).put("project", confirmed.project ?: JSONObject.NULL).put("undo", undo)
    }

    private suspend fun move(stored: String, before: Filing?, target: String, projectId: String?, legacyStoreMove: Boolean,
        expectedCwd: String? = null, guard: Filing? = null): Change {
        val canonical = client.nativeSessionAuthority()
        require(expectedCwd == null && guard == null || canonical) { "Workspace change was not confirmed." }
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
            NativeOperations(client).setNativeWorkspace(lease, target, expectedCwd ?: guard?.cwd, guard?.revision, guard?.generation)
        }
        val confirmed = filing(stored)
        require(confirmed != null && sameNativeFolder(confirmed.cwd, target) &&
            (projectId == null || confirmed.project?.string("id").orEmpty() == projectId)) {
            "The conversation folder was not confirmed. Refresh before retrying."
        }
        if (projectId == null) require(guard != null && confirmed.fresh && confirmed.membershipKnown && confirmed.membership == guard.membership) {
            "The chat moved again."
        }
        val undo = before?.takeIf { projectId != null && canonical && it.cwd.isNotBlank() && !sameNativeFolder(it.cwd, confirmed.cwd) }?.let {
            json("cwd" to it.cwd, "project" to it.project, "expected_cwd" to confirmed.cwd, "expected_project_id" to projectId)
        }
        return Change(moved.put("session_id", stored).put("cwd", confirmed.cwd).put("project", confirmed.project ?: JSONObject.NULL)
            .put("undo", undo ?: JSONObject.NULL), confirmed)
    }
    /**
     * An empty chat follows its new folder: no label of its own, so Hermes files it by that folder. "No project" needs the label "" where the
     * profile's own folder lies inside a project ([homeOwned]).
     */
    private suspend fun fileFresh(stored: String, before: Filing, target: String, projectId: String, homeOwned: Boolean = false, legacyStoreMove: Boolean = false): JSONObject {
        val label = if (homeOwned) "" else null
        if (before.membership == label) return move(stored, before, target, projectId, legacyStoreMove).result
        require(before.membershipKnown && before.revision != null && before.generation != null) { "Refresh Projects first." }
        if (sameNativeFolder(before.cwd, target)) return setMembership(stored, before, label)
        // Keep the old label until the chat has reached the folder it will work in.
        val moved = move(stored, before, target, null, legacyStoreMove = false, guard = before).confirmed
        return try {
            setMembership(stored, moved, label).put("undo", JSONObject.NULL)
        } catch (e: Exception) {
            if (e is CancellationException || moved.revision == null || moved.generation == null) throw e
            try { move(stored, moved, before.cwd, before.project?.string("id").orEmpty(), legacyStoreMove = false, guard = moved) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Leave a folder or membership that has already changed alone. */ }
            throw e
        }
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
            "/api/projects/tree" -> {
                require(method == "GET")
                val tree = client.nativeRpc("projects.tree")
                return withContext(Dispatchers.Default) { json("projects" to JSONObject().apply {
                    tree.rows("projects").forEach { node ->
                        node.string("id").takeIf(String::isNotBlank)?.let { put(it, json("sessionCount" to node.opt("sessionCount"), "lastActive" to node.opt("lastActive"))) }
                    }
                }) }
            }
            "/api/projects/detail" -> {
                require(method == "GET")
                val project = client.nativeRpc("projects.get", identity()).getJSONObject("project")
                // No limit of our own: Hermes counts session_limit over all chats of the profile, so the older ones of a project would be missing.
                val tree = client.nativeRpc("projects.project_sessions", json("project_id" to id))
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
                // Row 369: Hermes keeps the icon and the colour, and "" clears either (`hermes_cli/projects_db.py:301-313` stores NULL).
                val params = identity().put("name", name()).put("description", description())
                if (data.has("icon")) params.put("icon", data.optString("icon"))
                if (data.has("color")) params.put("color", data.optString("color"))
                return client.nativeRpc("projects.update", params)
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
                if (before != null && before.fresh) {
                    val home = client.nativeRpc("projects.for_cwd")
                    require(home.string("cwd").isNotBlank()) { "Couldn't confirm the folder. Try again." }
                    return fileFresh(stored, before, home.string("cwd"), "", homeOwned = home.optJSONObject("project") != null, legacyStoreMove = true).put("detached", true)
                }
                if (before?.membershipKnown == true) return setMembership(stored, before, "").put("detached", true)
                // Hermes files a chat under the project that owns its folder; moving it to the profile's own folder takes it out.
                val home = client.nativeRpc("projects.for_cwd")
                require(home.string("cwd").isNotBlank() && home.optJSONObject("project") == null) { "Hermes has no folder outside a project to move this chat to." }
                return move(stored, before, home.string("cwd"), "", legacyStoreMove = true).result.put("detached", true)
            }
            "/api/projects/assign" -> {
                val stored = changedSession()
                val before = filing(stored)
                if (data.optBoolean("profile_default")) {
                    // The phone captured this path from the profile's unfiled, acknowledged shell.
                    val target = folder(data.string("path"))
                    val projectId = projectAt(target)?.string("id").orEmpty()
                    if (before?.fresh == true) return fileFresh(stored, before, target, "", homeOwned = projectId.isNotBlank())
                    return move(stored, before, target, projectId, legacyStoreMove = false).result
                }
                var project = client.nativeRpc("projects.get", identity()).getJSONObject("project")
                require(!project.optBoolean("archived")) { "Choose an active project" }
                if (before?.membershipKnown == true && before.fresh != true && !data.optBoolean("link")) return setMembership(stored, before, id)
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
                if (before?.membershipKnown == true && before.fresh != true) return setMembership(stored, before, id)
                require(selected.isNotBlank() && project.rows("folders").any { it.string("path") == selected }) { "Link a computer folder first." }
                val target = folder(selected)
                val owning = projectAt(target)
                require(owning?.string("id") == id) { "That folder already belongs to another project." }
                if (before?.fresh == true) return fileFresh(stored, before, target, id)
                return move(stored, before, target, id, legacyStoreMove = false).result
            }
            "/api/projects/undo" -> {
                val stored = changedSession()
                val before = filing(stored)
                if (data.has("membership")) {
                    require(data.has("expected_membership") && (data.isNull("membership") || data.opt("membership") is String) &&
                        (data.isNull("expected_membership") || data.opt("expected_membership") is String)) { "The chat moved again." }
                    require(before != null && before.membershipKnown && before.membership == (data.opt("expected_membership") as? String) &&
                        (before.cwd == data.string("expected_cwd") || sameNativeFolder(before.cwd, data.string("expected_cwd")))) { "The chat moved again." }
                    return setMembership(stored, before, data.opt("membership") as? String)
                }
                require(before != null && sameNativeFolder(before.cwd, data.string("expected_cwd")) &&
                    before.project?.string("id").orEmpty() == data.string("expected_project_id")) { "The chat moved again." }
                val target = folder(data.string("cwd"))
                val projectId = data.optJSONObject("project")?.string("id").orEmpty()
                require(projectAt(target)?.string("id").orEmpty() == projectId) { "The project changed." }
                return move(stored, before, target, projectId, legacyStoreMove = true, expectedCwd = before.cwd).result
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
