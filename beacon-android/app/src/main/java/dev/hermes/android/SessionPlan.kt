package dev.hermes.android

import dev.hermes.android.core.string
import dev.hermes.android.core.objects
import org.json.JSONArray
import org.json.JSONObject

/** The compact plan/goal block a chat shows above its composer: Hermes' stored goal and newest todo plan. */
internal const val CHAT_PLAN_KIND = "chat-plan"
private const val CHAT_PLAN_ITEMS = 64

data class ChatPlan(val goal: JSONObject? = null, val todos: JSONArray? = null, val todoRevision: Long = -1, val controlRevision: String = "") {
    val shown: Boolean get() = goal != null || (todos?.length() ?: 0) > 0
}

internal data class PlanTodo(val content: String, val status: String)

/** Hermes' goal snapshot as the block shows it (title, state, turn count); null for none or a cleared goal. */
private fun keptGoal(goal: JSONObject): JSONObject? {
    val title = goal.string("title").trim().take(500)
    val status = goal.string("status").trim().take(32)
    if (title.isBlank() || status == "cleared") return null
    return JSONObject().put("title", title).put("status", status)
        .put("turns_used", goal.optInt("turns_used", 0)).put("max_turns", goal.optInt("max_turns", 0))
}

/** Hermes' todo snapshot (`{todos, revision}`) bounded for the block and the saved copy. */
private fun readPlanTodos(value: JSONObject?): Pair<JSONArray, Long>? {
    val rows = value?.optJSONArray("todos") ?: return null
    val kept = JSONArray()
    rows.objects().take(CHAT_PLAN_ITEMS).forEach { todo ->
        val content = todo.string("content").trim().take(500)
        if (content.isBlank()) return@forEach
        kept.put(JSONObject().put("id", todo.string("id").take(160)).put("content", content)
            .put("status", todo.string("status").take(32)).put("parent", todo.string("parent").take(160)))
    }
    return kept to ((value.opt("revision") as? Number)?.toLong() ?: -1)
}

/** The plugin's stored plan reply (`{goal, todos}`). */
internal fun chatPlan(route: JSONObject): ChatPlan {
    val todos = readPlanTodos(route.optJSONObject("todos"))
    return ChatPlan(goal = route.optJSONObject("goal")?.let(::keptGoal), todos = todos?.first, todoRevision = todos?.second ?: -1)
}

/** A live `session.control.update` snapshot; a repeated revision changes nothing. */
internal fun ChatPlan.withControl(control: JSONObject?): ChatPlan {
    if (control == null) return this
    val revision = control.string("revision")
    if (revision.isNotBlank() && revision == controlRevision) return this
    return copy(goal = control.optJSONObject("goal")?.let(::keptGoal), controlRevision = revision)
}

/** A live `todo.updated` snapshot; an older revision is ignored. */
internal fun ChatPlan.withTodos(payload: JSONObject): ChatPlan {
    val todos = readPlanTodos(payload) ?: return this
    if (todos.second >= 0 && todos.second <= todoRevision) return this
    return copy(todos = todos.first, todoRevision = todos.second)
}

internal fun encodeChatPlan(plan: ChatPlan): String = JSONObject().apply {
    plan.goal?.let { put("goal", it) }
    plan.todos?.let { put("todos", JSONObject().put("todos", it).put("revision", plan.todoRevision)) }
    if (plan.controlRevision.isNotBlank()) put("control_revision", plan.controlRevision)
}.toString()

internal fun decodeChatPlan(raw: String?): ChatPlan {
    if (raw.isNullOrBlank()) return ChatPlan()
    val row = runCatching { JSONObject(raw) }.getOrNull() ?: return ChatPlan()
    val plan = chatPlan(row)
    return plan.copy(controlRevision = row.string("control_revision"))
}

/** The first [limit] todo rows the block draws, in priority order. */
internal fun planTodos(plan: ChatPlan, limit: Int = 4): List<PlanTodo> =
    plan.todos?.objects().orEmpty().take(limit).mapNotNull { todo ->
        val content = todo.string("content").trim()
        content.takeIf(String::isNotBlank)?.let { PlanTodo(it.take(200), todo.string("status")) }
    }

/** Hermes' own todo markers (tools/todo_tool.py), so the block reads like its TUI plan. */
internal fun planTodoMarker(status: String): String = when (status) {
    "completed" -> "[x]"
    "in_progress" -> "[>]"
    "cancelled" -> "[~]"
    else -> "[ ]"
}
