package dev.hermes.android.data

import dev.hermes.android.core.string
import org.json.JSONArray
import org.json.JSONObject

/**
 * One write Hermes is holding for your OK (round 3, idea 372). The plugin lists Hermes' own staged memory batches and skill
 * changes (`approval/write_approval.py` records, read by `list_pending`), so a card can offer Hermes' own approve instead of
 * telling the owner to type a command on the computer.
 */
data class WaitingChange(
    val id: String, val subsystem: String, val action: String, val summary: String,
    val name: String = "", val gist: String = "", val createdAt: Long = 0,
    val memory: WaitingMemoryReview? = null, val skill: WaitingSkillReview? = null,
    val changesIncomplete: Boolean = false,
    val noLongerWaiting: Boolean = false,
) {
    val incomplete: Boolean get() = changesIncomplete || memory?.incomplete == true
}

internal data class WaitingDecision(val change: WaitingChange, val approve: Boolean, val running: Boolean = true,
    val answer: String = "", val refusal: String = "") {
    val canRetry: Boolean get() = !running && refusal.isNotBlank() && !change.noLongerWaiting
}

internal const val WAITING_CHANGE_REFUSED = "Hermes did not apply that change"
internal const val WAITING_CHANGE_GONE = "That change is no longer waiting"

internal fun waitingDecisionRefusal(message: String): String = when (val line = message.trim()) {
    WAITING_CHANGE_GONE, "Reconnect before saving changes.", "Sign in again", "Can't reach Hermes" -> line
    else -> WAITING_CHANGE_REFUSED
}

/** A cached copy or a failed read cannot tell whether a refused write is still waiting. */
internal fun reconcileWaitingDecisions(receipts: Map<String, WaitingDecision>, live: JSONObject): Map<String, WaitingDecision> {
    if (live.optJSONArray("rows") == null || receipts.values.none { it.running || it.canRetry }) return receipts
    val listed = waitingRows(live).mapTo(HashSet()) { it.string("id") }
    return receipts.mapValues { (id, receipt) ->
        if ((receipt.running || receipt.canRetry) && id !in listed) receipt.copy(change = receipt.change.copy(noLongerWaiting = true)) else receipt
    }
}

data class WaitingMemoryReview(val target: String, val changes: List<WaitingMemoryChange>, val incomplete: Boolean)
data class WaitingMemoryChange(val op: String, val old: String, val new: String)
data class WaitingSkillReview(val description: String, val names: List<String>, val count: Int, val files: Boolean, val removals: List<String> = emptyList())

/** Read-only list of the waiting changes, and the one route that approves or discards one of them. */
internal const val PENDING_CHANGES_PATH = "/api/plugins/beacon/mobile/pending-changes"
internal const val PENDING_DECISION_PATH = "/api/plugins/beacon/mobile/pending-changes/decision"

/** The line an older helper gives us, or the name of a skill. */
internal fun waitingChangeDetail(change: WaitingChange): String = change.name.ifBlank { change.gist.ifBlank { change.summary } }

private fun waitingRows(response: JSONObject): Sequence<JSONObject> {
    val rows = response.optJSONArray("rows") ?: return emptySequence()
    return (0 until rows.length()).asSequence().mapNotNull(rows::optJSONObject)
        .filter { it.string("id").isNotBlank() && (it.string("subsystem") == "memory" || it.string("subsystem") == "skills") }
}

/** Memory and skill badge counts, without reading any proposal text. */
internal fun waitingCounts(response: JSONObject): Pair<Int, Int> {
    var memory = 0
    var skills = 0
    waitingRows(response).forEach { if (it.string("subsystem") == "memory") memory++ else skills++ }
    return memory to skills
}

private fun JSONArray?.reviewPaths(): List<String> = (0 until (this?.length() ?: 0)).mapNotNull { this?.opt(it) as? String }

fun parseWaitingChanges(response: JSONObject): List<WaitingChange> = waitingRows(response).map { row ->
    val id = row.string("id")
    val subsystem = row.string("subsystem")
    WaitingChange(id, subsystem, row.string("action"), row.string("summary"), row.string("name"), row.string("gist"),
        row.optLong("created_at").coerceAtLeast(0),
        memory = if (subsystem == "memory" && (row.has("changes") || row.has("changes_incomplete") || row.has("target"))) memoryReview(row) else null,
        skill = if (subsystem == "skills") row.optJSONObject("skill_review")?.let { skill ->
            WaitingSkillReview(skill.string("description"), skill.optJSONArray("names").reviewPaths(),
                skill.optInt("count"), skill.optBoolean("files"), skill.optJSONArray("removals").reviewPaths())
        } else null,
        changesIncomplete = row.optBoolean("changes_incomplete"),
    )
}.toList()

private fun memoryReview(row: JSONObject): WaitingMemoryReview {
    val target = row.string("target")
    val array = row.optJSONArray("changes")
    val changes = (0 until (array?.length() ?: 0)).mapNotNull { index ->
        val item = array?.optJSONObject(index) ?: return@mapNotNull null
        val old = item.opt("old") as? String ?: return@mapNotNull null
        val new = item.opt("new") as? String ?: return@mapNotNull null
        val op = item.string("op")
        val valid = when (op) {
            "add" -> old.isEmpty() && new.isNotBlank()
            "change" -> old.isNotBlank() && new.isNotBlank()
            "remove" -> old.isNotBlank() && new.isEmpty()
            else -> false
        }
        if (valid) WaitingMemoryChange(op, old, new) else null
    }
    val incomplete = row.optBoolean("changes_incomplete") || (target != "user" && target != "memory") ||
        changes.isEmpty() || changes.size != array?.length()
    return WaitingMemoryReview(target, changes, incomplete)
}

/** The body Hermes' own review handler takes: the record's id, its subsystem and the one decision the tap made. */
internal fun pendingDecision(change: WaitingChange, approve: Boolean): JSONObject =
    JSONObject().put("id", change.id).put("subsystem", change.subsystem).put("decision", if (approve) "approve" else "discard")

/**
 * What Hermes said it did, after its own headline, as the folded card's line: a memory `replace` overwrites the whole matched
 * entry (`write_approval_commands.py:91-99`, #117952), and the approver is the last person who can notice a clause went
 * missing. The plugin returns Hermes' lines bounded; nothing here is re-worded.
 */
internal fun pendingAnswerText(response: JSONObject): String {
    val lines = response.optJSONArray("lines") ?: return ""
    return (0 until lines.length()).map { lines.optString(it).trim() }.filter(String::isNotBlank).drop(1).joinToString("\n")
}
