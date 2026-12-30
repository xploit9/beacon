package dev.hermes.android.agentphone

import dev.hermes.android.phone.joinDots

import dev.hermes.android.ui.phoneDriverFailureWords
import org.json.JSONObject

/** The task detail read from the authenticated notification route; the push itself carries none of it. [state] "ready": the phone itself,
 *  downloaded and waiting to be set up. [reason]: why a task failed, one of the plugin's own fixed lines. */
internal data class AgentPhoneTaskDone(val id: String, val state: String, val steps: Int, val reason: String? = null)

/** The ready notice's tap: Settings > {name}'s phone, where the setup carries on. */
internal const val AGENT_PHONE_DEEP_LINK = "beacon://agent-phone"

private val TASK_DONE_ID = Regex("[A-Za-z0-9_-]{1,100}")

internal fun parseAgentPhoneTaskDone(route: JSONObject?): AgentPhoneTaskDone? {
    val task = route?.optJSONObject("task") ?: return null
    val id = (task.opt("id") as? String)?.takeIf(TASK_DONE_ID::matches) ?: return null
    // A task the owner stopped is no news to them.
    val state = (task.opt("state") as? String)?.takeIf { it in setOf("completed", "failed", "ready") } ?: return null
    val count = (task.opt("steps") as? Number)?.toDouble() ?: return null
    val steps = count.toInt().takeIf { it in 0..1_000_000 && it.toDouble() == count } ?: return null
    return AgentPhoneTaskDone(id, state, steps, (task.opt("message") as? String)?.takeIf { state == "failed" && it in phoneDriverFailureWords })
}

internal fun agentPhoneTaskDoneTitle(task: AgentPhoneTaskDone, assistantName: String, translate: (String) -> String): String {
    val state = translate(when (task.state) {
        "failed" -> "Couldn't finish · Open"
        "ready" -> "{name}'s phone is ready · Set it up"
        else -> "Done on {name}'s phone"
    }).replace("{name}", assistantName)
    if (task.state != "completed" || task.steps <= 0) return state
    val steps = translate(if (task.steps == 1) "1 step" else "{0} steps").replace("{0}", task.steps.toString())
    return joinDots(state, steps)
}
