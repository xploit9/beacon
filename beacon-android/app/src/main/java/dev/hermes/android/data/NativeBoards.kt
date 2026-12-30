package dev.hermes.android.data

import dev.hermes.android.core.*
import org.json.JSONObject

internal val boardStatuses = linkedMapOf("triage" to "Triage", "todo" to "To do", "scheduled" to "Scheduled", "ready" to "Ready", "running" to "Running", "blocked" to "Blocked", "review" to "Review", "done" to "Done", "archived" to "Archived")
/** [counts] is Hermes' per-status task count for the board (`_board_counts`, kanban plugin_api.py:1372), which the drawer's tile sums. */
internal data class NativeBoardChoice(val slug: String, val name: String, val counts: Map<String, Int> = emptyMap(), val projectId: String = "")
/**
 * A task as the board draws it. [runStartedAt] is the current run's start (Hermes' `current_run_started_at`, epoch seconds), so a
 * running card's clock starts from the fresh attempt after a retry; [createdAgeSeconds] is `age.created_age_seconds`.
 * [createdBy] is Hermes' `created_by`, the profile that made the card (a member role until the profile list names it).
 */
internal data class NativeBoardCard(
    val id: String, val title: String, val body: String, val status: String, val assignee: String, val priority: Int,
    val summary: String = "", val runStartedAt: Long? = null, val failures: Int = 0, val createdAgeSeconds: Long? = null,
    val projectId: String = "", val sessionId: String = "", val createdBy: String = "",
) {
    fun json(): JSONObject = json("id" to id, "title" to title, "body" to body, "status" to status, "assignee" to assignee, "priority" to priority)
}
private val boardTaskId = Regex("[A-Za-z0-9_-]{1,160}")
private val boardSlug = Regex("[a-z0-9][a-z0-9_-]{0,79}")
private val boardDraftId by lazy { Regex("[a-f0-9-]{36}") }

internal fun nativeBoardCard(row: JSONObject, column: String? = null): NativeBoardCard {
    val id = row.getString("id")
    require(id.matches(boardTaskId)) { "Invalid task identity" }
    val status = column ?: row.getString("status")
    require(status in boardStatuses) { "This task uses an unsupported status" }
    return NativeBoardCard(
        id, row.string("title"), row.string("body"), status, row.string("assignee"), row.optInt("priority"), row.string("latest_summary"),
        runStartedAt = row.optLong("current_run_started_at").takeIf { it > 0 },
        failures = row.optInt("consecutive_failures"),
        createdAgeSeconds = row.optJSONObject("age")?.optLong("created_age_seconds")?.takeIf { it > 0 },
        projectId = row.string("project_id"),
        sessionId = row.string("session_id"),
        createdBy = row.string("created_by"),
    )
}
internal fun nativeBoardCards(document: JSONObject): List<NativeBoardCard> = document.rows("columns").flatMap { column ->
    column.rows("tasks").map { row -> nativeBoardCard(row, column.getString("name")) }
}.distinctBy { it.id }

internal fun boardTaskFields(title: String, body: String, assignee: String, assignedBefore: String = ""): JSONObject {
    require(title.isNotBlank() && title.length <= 160) { "Enter a title of up to 160 characters" }
    require(body.length <= 16_000) { "Keep the description under 16,000 characters" }
    require(assignee.length <= 80 && assignee.none { it.isISOControl() }) { "Invalid bot profile" }
    // A new task without a bot leaves the field out; a saved one keeps its bot unless Hermes gets the empty name.
    return json("title" to title.trim(), "body" to body).apply { if (assignee.isNotBlank() || assignedBefore.isNotBlank()) put("assignee", assignee.trim()) }
}
internal fun boardMoveFields(status: String): JSONObject {
    require(status in boardStatuses && status != "running") { "Hermes starts a task when its worker claims it" }
    return json("status" to status)
}

/** Same native Kanban records and workflow rules as the dashboard; no secondary board database. */
internal const val KANBAN_BOARDS_KEY = "kanban:boards"
internal fun kanbanBoardKey(board: String) = "kanban:board:$board"
internal fun nativeBoardChoices(result: JSONObject): Pair<List<NativeBoardChoice>, String> = result.rows("boards").map { row ->
    val slug = row.getString("slug"); require(validBoardSlug(slug)) { "Invalid board identity" }
    val counts = row.optJSONObject("counts")?.let { counts -> counts.keys().asSequence().associateWith { counts.optInt(it) }.filterValues { it > 0 } }.orEmpty()
    NativeBoardChoice(slug, row.string("name", slug), counts, row.string("project_id"))
} to result.string("current", "default")

/** Row 242: one task's comments, runs and full result from Hermes' `GET /tasks/{id}`. */
internal data class NativeTaskComment(val id: Long, val author: String, val body: String, val createdAt: Long)
internal data class NativeTaskRun(
    val id: Long, val profile: String, val startedAt: Long?, val endedAt: Long?,
) {
    val active: Boolean get() = endedAt == null
}
internal data class NativeTaskDetail(
    val task: NativeBoardCard, val result: String = "", val comments: List<NativeTaskComment> = emptyList(),
    val runs: List<NativeTaskRun> = emptyList(),
) {
    val activeRun: NativeTaskRun? get() = runs.lastOrNull { it.active }
}
internal data class NativeTaskLog(val exists: Boolean, val content: String)
internal data class NativeTriageOutcome(val ok: Boolean, val reason: String = "")

internal fun nativeTaskDetail(response: JSONObject): NativeTaskDetail {
    val row = response.getJSONObject("task")
    val comments = response.rows("comments").map { comment ->
        NativeTaskComment(comment.optLong("id"), comment.string("author"), comment.string("body"), comment.optLong("created_at"))
    }
    val runs = response.rows("runs").mapNotNull { run ->
        val id = run.optLong("id")
        if (id <= 0) null else NativeTaskRun(
            id, run.string("profile"),
            run.optLong("started_at").takeIf { it > 0 }, run.optLong("ended_at").takeIf { it > 0 },
        )
    }
    return NativeTaskDetail(nativeBoardCard(row), row.string("result"), comments, runs)
}

internal fun nativeTaskLog(response: JSONObject): NativeTaskLog =
    NativeTaskLog(response.optBoolean("exists"), response.string("content"))

internal fun nativeTriageOutcome(response: JSONObject): NativeTriageOutcome = NativeTriageOutcome(
    response.optBoolean("ok"), response.string("reason"),
)

internal const val KANBAN_LOG_TAIL_BYTES = 64 * 1024

/** [keep] receives each parsed read so the next open can start from it. */
internal class NativeBoards(private val client: BeaconClient, private val keep: (String, JSONObject) -> Unit = { _, _ -> }) {
    suspend fun choices(): Pair<List<NativeBoardChoice>, String> {
        val result = client.nativeGet("/api/plugins/kanban/boards", maxBytes = 1024 * 1024)
        return nativeBoardChoices(result).also { keep(KANBAN_BOARDS_KEY, result) }
    }
    private suspend fun request(board: String, path: String, method: String = "GET", data: JSONObject? = null, query: Map<String, String> = emptyMap()): JSONObject {
        require(validBoardSlug(board)) { "Choose an available board" }
        return client.nativeGet("/api/plugins/kanban/$path", mapOf("board" to board) + query, method, data, maxBytes = 8 * 1024 * 1024)
    }
    suspend fun read(board: String): List<NativeBoardCard> {
        val document = request(board, "board")
        return nativeBoardCards(document).also { keep(kanbanBoardKey(board), document) }
    }
    suspend fun detail(board: String, id: String): NativeBoardCard = nativeBoardCard(request(board, taskPath(id)).getJSONObject("task"))
    /** Row 242: the full task with comments and runs; the board card's [NativeBoardCard.summary] stays the short preview. */
    suspend fun taskDetail(board: String, id: String): NativeTaskDetail = nativeTaskDetail(request(board, taskPath(id)))
    suspend fun log(board: String, id: String, tail: Int = KANBAN_LOG_TAIL_BYTES): NativeTaskLog {
        require(tail in 1..2_000_000) { "Choose a log size" }
        return nativeTaskLog(request(board, "${taskPath(id)}/log", query = mapOf("tail" to tail.toString())))
    }
    suspend fun addComment(board: String, id: String, text: String): Boolean {
        require(text.isNotBlank() && text.length <= 16_000) { "Enter a comment" }
        return request(board, "${taskPath(id)}/comments", "POST", json("body" to text.trim())).optBoolean("ok")
    }
    suspend fun specify(board: String, id: String): NativeTriageOutcome =
        nativeTriageOutcome(request(board, "${taskPath(id)}/specify", "POST", JSONObject()))
    suspend fun decompose(board: String, id: String): NativeTriageOutcome =
        nativeTriageOutcome(request(board, "${taskPath(id)}/decompose", "POST", JSONObject()))
    suspend fun terminateRun(board: String, runId: Long, reason: String = ""): Boolean {
        require(runId > 0) { "Choose an active run" }
        require(reason.length <= 2_000) { "Keep the reason under 2,000 characters" }
        val body = if (reason.isBlank()) JSONObject() else json("reason" to reason)
        return request(board, "runs/$runId/terminate", "POST", body).optBoolean("ok")
    }
    /** The new task, and Hermes' warning when no dispatcher will start an assigned one (blank otherwise). */
    suspend fun create(board: String, fields: JSONObject, key: String): Pair<NativeBoardCard, String> {
        require(key.matches(boardDraftId)) { "Invalid saved draft identity" }
        val result = request(board, "tasks", "POST", fields.shallowCopy().put("idempotency_key", "beacon-$key"))
        return nativeBoardCard(result.getJSONObject("task")) to result.string("warning")
    }
    suspend fun update(board: String, id: String, fields: JSONObject): NativeBoardCard = nativeBoardCard(request(board, taskPath(id), "PATCH", fields).getJSONObject("task"))
    suspend fun delete(board: String, id: String) { require(request(board, taskPath(id), "DELETE").optBoolean("deleted")) { "Deletion was not confirmed" } }
    private fun taskPath(id: String): String { require(id.matches(boardTaskId)); return "tasks/$id" }
}
internal fun validBoardSlug(slug: String): Boolean = slug.matches(boardSlug)
