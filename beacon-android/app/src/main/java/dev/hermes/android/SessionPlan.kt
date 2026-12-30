package dev.hermes.android

import dev.hermes.android.core.Draft
import dev.hermes.android.core.Scope
import dev.hermes.android.core.string
import dev.hermes.android.core.objects
import org.json.JSONArray
import org.json.JSONObject

internal const val CHAT_PLAN_KIND = "chat-plan"
private const val CHAT_PLAN_ITEMS = 64

data class ChatPlan(
    val goal: JSONObject? = null,
    val todos: JSONArray? = null,
    val todoRevision: Long = -1,
    val controlRevision: String = "",
    val loop: JSONObject? = null,
    val heartbeat: JSONObject? = null,
    val loopKnown: Boolean = loop != null,
    val heartbeatKnown: Boolean = heartbeat != null,
    val goalKnown: Boolean = goal != null,
    val todosKnown: Boolean = todos != null,
    val goalVersion: Long = 0,
    val todoVersion: Long = 0,
    val todoSource: String = "",
    val doneAdmission: String = "",
    val completionRow: String = "",
    val terminalAdmission: String = "",
    val terminalRow: String = "",
    val completionDismissed: Boolean = false,
)

internal data class GoalEditor(val scope: Scope? = null, val original: Draft.GoalEdit? = null, val busy: Boolean = false, val notice: String = "") {
    val armed: Boolean get() = original != null
}

/** Keep only the owner's display fields, bounded before writing the encrypted projection. */
private fun keptAutomation(value: JSONObject): JSONObject? {
    val prompt = value.string("prompt").trim().take(500)
    val status = value.string("status").trim().take(32)
    if (prompt.isBlank() || status == "cleared") return null
    return JSONObject().put("prompt", prompt).put("status", status).put("mode", value.string("mode").take(32)).apply {
        for (key in listOf("interval_seconds", "current_delay", "times", "max_ticks", "ticks_fired", "next_due_at", "fire_count")) {
            (value.opt(key) as? Number)?.let { put(key, it) }
        }
        value.string("until").take(500).takeIf(String::isNotBlank)?.let { put("until", it) }
        if (value.optBoolean("deferred_by_goal")) put("deferred_by_goal", true)
        if (value.optBoolean("awaiting_response")) put("awaiting_response", true)
    }
}

internal data class PlanTodo(val content: String, val status: String, val parent: String = "")

private fun keptGoal(goal: JSONObject): JSONObject? {
    val title = goal.string("title").trim()
    val status = goal.string("status").trim().take(32)
    if (title.isBlank() || status.isBlank() || status == "cleared") return null
    return JSONObject().put("title", title).put("status", status)
        .put("turns_used", goal.optInt("turns_used", 0)).put("max_turns", goal.optInt("max_turns", 0))
        .apply {
            for (key in listOf("created_at", "updated_at")) {
                val time = goal.optDouble(key)
                if (time.isFinite() && time > 0) put(key, time)
            }
            if (goal.optJSONObject("wait_barrier") != null) put("wait_barrier", JSONObject())
            // Blank when Hermes sends none; the key tells a kept pause from one an older app saved without it.
            if (status == "paused") put("paused_reason", goal.string("paused_reason").trim().take(500))
        }
}

private fun readPlanTodos(value: JSONObject?): Pair<JSONArray, Long>? {
    val rows = value?.optJSONArray("todos") ?: return null
    val kept = JSONArray()
    rows.objects().take(CHAT_PLAN_ITEMS).forEach { todo ->
        val content = todo.string("content").trim().take(500)
        if (content.isNotBlank()) {
            kept.put(JSONObject().put("id", todo.string("id").take(160)).put("content", content)
                .put("status", todo.string("status").take(32)).put("parent", todo.string("parent").take(160)))
        }
    }
    return kept to ((value.opt("revision") as? Number)?.toLong() ?: -1)
}

internal fun chatPlan(route: JSONObject): ChatPlan {
    val todos = readPlanTodos(route.optJSONObject("todos"))
    return ChatPlan(goal = route.optJSONObject("goal")?.let(::keptGoal), todos = todos?.first, todoRevision = todos?.second ?: -1,
        goalKnown = route.has("goal"), todosKnown = route.has("todos"),
        loop = route.optJSONObject("loop")?.let(::keptAutomation), heartbeat = route.optJSONObject("heartbeat")?.let(::keptAutomation),
        loopKnown = route.has("loop"), heartbeatKnown = route.has("heartbeat"))
}

internal fun ChatPlan.withControl(control: JSONObject?, admission: String = ""): ChatPlan {
    if (control == null) return this
    val revision = control.string("revision")
    if (goalKnown && revision.isNotBlank() && revision == controlRevision) return this
    var next = this
    if (control.has("goal")) next = next.withGoal(control.optJSONObject("goal")?.let(::keptGoal), revision, admission)
    if (control.has("loop")) next = next.copy(loop = control.optJSONObject("loop")?.let(::keptAutomation))
    if (control.has("heartbeat")) next = next.copy(heartbeat = control.optJSONObject("heartbeat")?.let(::keptAutomation))
    return next.copy(controlRevision = revision)
}

// A saved heartbeat can be newer than this snapshot; the wire cannot target a finished loop.
internal fun loopStopAvailable(loop: JSONObject): Boolean = loop.string("status") in setOf("active", "paused")

/** A sent loop or heartbeat command is confirmed only by Hermes' returned state. */
internal fun controlActionAccepted(action: String, control: JSONObject): Boolean {
    val (kind, verb) = action.split('.', limit = 2).takeIf { it.size == 2 } ?: return false
    if (kind !in setOf("loop", "heartbeat") || !control.has(kind)) return false
    val state = control.optJSONObject(kind)
    return when (verb) {
        "pause" -> state?.string("status") == "paused"
        "resume" -> state?.string("status") == "active"
        "clear" -> kind == "heartbeat" && (state == null || state.string("status") == "cleared")
        "stop" -> kind == "loop" && (state == null || state.string("status") == "cleared")
        else -> false
    }
}

internal fun printedControl(name: String, argument: String, result: JSONObject): String? {
    if (result.optBoolean("error")) return null
    val word = argument.trim().lowercase()
    val output = result.optJSONObject("dispatch")?.string("output") ?: result.string("output")
    if (name == "goal") return when {
        dev.hermes.android.ui.clearsGoal(word) && output.trim() == "✓ Goal cleared." -> "goal.clear"
        word == "pause" && output.startsWith("⏸ Goal paused: ") -> "goal.pause"
        word == "resume" && output.startsWith("▶ Goal resumed: ") -> "goal.resume"
        else -> null
    }
    if (name !in setOf("loop", "heartbeat", "hb", "proactive") || word in setOf("", "status", "help", "--help", "-h")) return null
    return when {
        word == "pause" && output.startsWith("⏸ Loop paused: ") -> "loop.pause"
        word == "resume" && output.startsWith("▶ Loop resumed (") -> "loop.resume"
        word in setOf("stop", "clear", "cancel", "off") && output.trim() == "✓ Loop stopped." -> "loop.stop"
        output.startsWith("↻ Loop set (") -> "loop.set"
        else -> null
    }
}

internal fun printedControlConfirmed(action: String, control: JSONObject?): Boolean {
    control ?: return false
    val kind = action.substringBefore('.')
    val state = control.optJSONObject(kind) ?: control.optJSONObject("heartbeat").takeIf { kind == "loop" }
    if (action == "loop.stop") return controlActionAccepted(action, control) &&
        control.optJSONObject("heartbeat")?.string("status") !in setOf("active", "paused")
    return when (action.substringAfter('.')) {
        "set" -> control.optJSONObject("loop")?.string("status") in setOf("active", "done", "paused")
        "pause" -> state?.string("status") == "paused"
        "resume" -> state?.string("status") == "active"
        "clear" -> control.has(kind) && control.isNull(kind)
        else -> false
    }
}

internal fun ChatPlan.loopDueMs(): Long? = loop?.takeIf {
    it.string("status") == "active" && !it.optBoolean("awaiting_response") && !it.optBoolean("deferred_by_goal")
}?.optDouble("next_due_at")?.takeIf { it.isFinite() && it > 0 }?.let { (it * 1000).toLong() }

private fun ChatPlan.withGoal(next: JSONObject?, revision: String, admission: String = ""): ChatPlan {
    val sameGoal = next != null && goal != null && next.string("title") == goal.string("title") &&
        next.optDouble("created_at", 0.0) == goal.optDouble("created_at", 0.0)
    val done = next?.string("status") == "done"
    val proof = if (done) admission.ifBlank { if (sameGoal) doneAdmission else "" } else ""
    val row = when {
        proof.isNotBlank() && terminalAdmission == proof -> terminalRow
        sameGoal && done -> completionRow
        else -> ""
    }
    return copy(goal = next, goalKnown = true, controlRevision = revision, goalVersion = goalVersion + 1,
        doneAdmission = proof, completionRow = row, completionDismissed = sameGoal && done && completionDismissed)
}

internal fun ChatPlan.withTerminalReply(admission: String, row: String): ChatPlan {
    if (admission.isBlank() || row.isBlank()) return this
    val linked = doneAdmission == admission && goal?.string("status") == "done"
    return copy(terminalAdmission = admission, terminalRow = row, completionRow = if (linked) row else completionRow)
}

internal fun ChatPlan.withTodos(payload: JSONObject, source: String = ""): ChatPlan {
    val incoming = readPlanTodos(payload) ?: return this
    if (source == todoSource && incoming.second >= 0 && incoming.second <= todoRevision) return this
    return copy(todos = incoming.first, todosKnown = true, todoRevision = incoming.second,
        todoVersion = todoVersion + 1, todoSource = source)
}

/** Stored reads settle each field only if it has not advanced since that read started. */
internal fun ChatPlan.withStoredPlan(incoming: ChatPlan, started: ChatPlan): ChatPlan {
    val control = if (controlRevision == started.controlRevision) copy(
        loop = if (incoming.loopKnown) incoming.loop else loop,
        heartbeat = if (incoming.heartbeatKnown) incoming.heartbeat else heartbeat) else this
    val settled = if (incoming.goalKnown && goalVersion == started.goalVersion &&
        (!goalKnown || incoming.goal?.toString() != this.goal?.toString())) {
        control.withGoal(incoming.goal, incoming.controlRevision)
    } else control
    return if (incoming.todosKnown && todoVersion == started.todoVersion) {
        val older = todoSource.isNotBlank() && incoming.todoRevision >= 0 && incoming.todoRevision < todoRevision
        if (older || todosKnown && todoRevision == incoming.todoRevision && incoming.todos?.toString() == todos?.toString()) settled
        else settled.copy(todos = incoming.todos, todosKnown = true, todoRevision = incoming.todoRevision,
            todoVersion = todoVersion + 1, todoSource = incoming.todoSource.ifBlank { todoSource })
    } else settled
}

internal fun ChatPlan.withCachedPlan(cached: ChatPlan): ChatPlan {
    val control = if (controlRevision.isBlank()) copy(loop = cached.loop, heartbeat = cached.heartbeat) else this
    val goal = if (!goalKnown && cached.goalKnown) {
        control.copy(goal = cached.goal, goalKnown = true, controlRevision = cached.controlRevision,
            completionRow = cached.completionRow, completionDismissed = cached.completionDismissed)
    } else control
    return if (!todosKnown && cached.todosKnown) {
        goal.copy(todos = cached.todos, todosKnown = true, todoRevision = cached.todoRevision, todoSource = cached.todoSource)
    } else goal
}

internal fun encodeChatPlan(plan: ChatPlan): String = JSONObject().apply {
    if (plan.goalKnown) put("goal", plan.goal ?: JSONObject.NULL)
    plan.loop?.let { put("loop", it) }
    plan.heartbeat?.let { put("heartbeat", it) }
    if (plan.todosKnown) put("todos", plan.todos?.let { JSONObject().put("todos", it).put("revision", plan.todoRevision) } ?: JSONObject.NULL)
    if (plan.controlRevision.isNotBlank()) put("control_revision", plan.controlRevision)
    if (plan.todoSource.isNotBlank()) put("todo_source", plan.todoSource)
    if (plan.completionRow.isNotBlank()) put("goal_completion_row", plan.completionRow)
    if (plan.completionDismissed) put("goal_completion_dismissed", true)
}.toString()

internal fun decodeChatPlan(raw: String?): ChatPlan {
    if (raw.isNullOrBlank()) return ChatPlan()
    val row = runCatching { JSONObject(raw) }.getOrNull() ?: return ChatPlan()
    // A pause saved without its reason takes Hermes' next answer, even under the same revision.
    val unread = row.optJSONObject("goal")?.let { it.string("status") == "paused" && !it.has("paused_reason") } == true
    return chatPlan(row).copy(controlRevision = if (unread) "" else row.string("control_revision"), todoSource = row.string("todo_source"),
        completionRow = row.string("goal_completion_row"), completionDismissed = row.optBoolean("goal_completion_dismissed"))
}

internal fun planTodos(plan: ChatPlan, limit: Int = CHAT_PLAN_ITEMS): List<PlanTodo> =
    plan.todos?.objects().orEmpty().take(limit).mapNotNull { todo ->
        val content = todo.string("content").trim()
        content.takeIf(String::isNotBlank)?.let { PlanTodo(it, todo.string("status"), todo.string("parent")) }
    }

internal fun goalElapsedSeconds(goal: JSONObject): Long? {
    val started = goal.optDouble("created_at")
    val ended = goal.optDouble("updated_at")
    return if (started.isFinite() && started > 0 && ended.isFinite() && ended >= started) (ended - started).toLong() else null
}
