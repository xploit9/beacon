package dev.hermes.android.ui

import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.HistoryWhitespace
import org.json.JSONObject

/**
 * APP-10: Hermes names a profile with no name of its own after the computer it runs on and marks the row (`display_name_from_machine`,
 * hermes_cli/web_routers/profiles.py:1013-1021). That name is nobody's choice, so it never stands where a profile's own name goes.
 */
internal fun profileOwnName(row: JSONObject?): String =
    if (row == null || row.optBoolean("display_name_from_machine")) "" else row.string("display_name").trim()
internal fun profileDisplayName(profileId: String, profiles: List<JSONObject>): String =
    profiles.firstOrNull { it.string("name") == profileId }?.let(::profileOwnName)?.takeIf(String::isNotBlank) ?: profileId
/** A profile id as words, for a profile Hermes has no name for: "coder" reads "Coder", "my-work_2" reads "My work 2". */
internal fun readableProfileId(profileId: String): String = profileId.split('-', '_').filter(String::isNotBlank).joinToString(" ").trim().replaceFirstChar(Char::uppercase)
/**
 * The name a chat titles itself with for [profileId] (review R29 Should 1): Hermes' display name when it gives one other than the id; else, on the
 * assistant's own profile ([assistantProfile]) only, the assistant's name; else the id made readable. Never the bare id: Hermes leaves the display name
 * empty until someone renames the profile, and "default" or "coder" reads like a placeholder. Another profile's chat never claims the assistant's name.
 */
internal fun profileTitle(profileId: String, profiles: List<JSONObject>, assistantName: String, assistantProfile: String): String =
    profileTitle(profileId, profiles.firstOrNull { it.string("name") == profileId }, assistantName, assistantProfile)

private fun profileTitle(profileId: String, row: JSONObject?, assistantName: String, assistantProfile: String): String =
    profileOwnName(row).takeIf { it.isNotBlank() && it != profileId }
        ?: assistantName.trim().takeIf { it.isNotBlank() && profileId == assistantProfile }
        ?: readableProfileId(profileId).ifBlank { assistantName }
/** [profileTitle], with the id in brackets when another listed profile reads the same: two menu rows never look alike. */
internal fun distinctProfileTitle(profileId: String, profiles: List<JSONObject>, assistantName: String, assistantProfile: String): String {
    val title = profileTitle(profileId, profiles, assistantName, assistantProfile)
    val seen = HashSet<String>()
    val twin = profiles.any { row ->
        val other = row.string("name")
        other != profileId && seen.add(other) && profileTitle(other, row, assistantName, assistantProfile).equals(title, ignoreCase = true)
    }
    return if (twin) "$title ($profileId)" else title
}
/** The notice after a saved change whose screen copy could not be saved: with no notice of its own, only the plain sentence (review R29 Nice 2). */
internal fun refreshPageNotice(message: String): String = if (message.isBlank()) "Refresh this page." else "$message. Refresh this page."
internal fun profileDisplayLabel(profileId: String, profiles: List<JSONObject>, loading: Boolean): String =
    if (loading) "Loading profile…" else profileDisplayName(profileId, profiles)


internal fun choiceDisplayLabel(value: String, labels: Map<String, String>, offered: Boolean): String =
    labels[value]?.takeIf(String::isNotBlank) ?: value.ifBlank { if (offered) "Default" else "Choose" }

internal fun chatModelLabel(conversationModel: String, profileDefault: String): String = conversationModel.ifBlank { profileDefault }
internal fun chatReasoningLabel(conversationEffort: String, sessionEffort: String, profileDefault: String): String = conversationEffort.ifBlank { sessionEffort }.ifBlank { profileDefault }
/** The chip names the chat's model as the model picker does: the picker's label for it, else its id read as a name (never the raw id). */
internal fun chatModelTitle(model: String, groups: List<JSONObject>): String {
    if (model.isBlank()) return ""
    val listed = groups.firstNotNullOfOrNull { group -> group.rows("models").firstOrNull { it.string("id") == model || group.string("provider_id") + "/" + it.string("id") == model } }
    return modelTitle(listed?.string("label").orEmpty(), listed?.string("id") ?: model)
}
/** The composer chip's name, on one line (owner, 30 Nov): [title] without a route or provider before it or a note in brackets after it. The model sheet and
 *  the chip's spoken label keep [title] whole. */
internal fun chipModelName(title: String): String {
    val bare = title.replace(trailingModelNote, "").trim()
    return (if ('/' in bare) readableModelName(bare) else bare).ifBlank { title }
}
private val trailingModelNote = Regex("""\s*\([^()]*\)$""")

internal data class HistoryAttachmentReference(val kind: String, val name: String, val path: String = "")
internal data class HistoryAttachmentPresentation(val text: String, val attachments: List<HistoryAttachmentReference>)

private val historyAttachmentReference = Regex("""(^|[ \t])@(image|file):(`[^`\r\n]+`|"[^"\r\n]+"|'[^'\r\n]+'|[^ \t\r\n]+)""")
private val attachmentUuidPrefix = Regex("""(?i)^(?:[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}|[0-9a-f]{32})-""")
/**
 * What Hermes' @-reference expander appends below the typed text and stores with the row (agent/context_references.py): each file's type, size and
 * path on the host. Hermes drops it the same way for titles (agent/title_generator.py, _CONTEXT_FOOTER_RE); the references themselves stay as chips.
 */
private val hermesContextFooter = Regex("""(?:\r?\n){1,2}--- (?:Context Warnings|Attached Context) ---\r?\n.*""", RegexOption.DOT_MATCHES_ALL)

/** [text] without Hermes' footer (above): what is below the owner's words of a stored user row and is never theirs. */
internal fun withoutHermesContextFooter(text: String): String =
    if ("\n--- " !in text) text else text.replace(hermesContextFooter, "")

internal fun historyAttachmentPresentation(source: String): HistoryAttachmentPresentation {
    val normalized = withoutHermesContextFooter(source)
    if ("@file:" !in normalized && "@image:" !in normalized) return HistoryAttachmentPresentation(normalized, emptyList())
    val attachments = mutableListOf<HistoryAttachmentReference>()
    // Keep untouched lines and their original delimiters, including Markdown hard breaks.
    val text = StringBuilder()
    var lastEnd = 0
    var referenceLine = false
    Regex("""[^\r\n]+""").findAll(normalized).forEach { content ->
        val line = content.value
        val before = normalized.substring(lastEnd, content.range.first)
        lastEnd = content.range.last + 1
        // Native Hermes quotes any path with spaces, so an unquoted reference ends at the first space.
        historyAttachmentReference.findAll(line).forEach { match ->
            val path = match.groupValues[3].trim().removeSurrounding("`").removeSurrounding("\"").removeSurrounding("'")
            val filename = path.substringAfterLast('/').substringAfterLast('\\').replaceFirst(attachmentUuidPrefix, "")
            attachments += HistoryAttachmentReference(match.groupValues[2], filename.ifBlank { if (match.groupValues[2] == "image") "Image" else "File" }, path)
        }
        val matches = historyAttachmentReference.findAll(line).toList()
        val visible = historyAttachmentReference.replace(line) { it.groupValues[1] }
        if (matches.isNotEmpty() && visible.isBlank()) {
            if (!referenceLine && text.isNotEmpty()) {
                // Keep intentional blank lines preceding the first appended file line.
                text.append(before.removeSuffix("\n").removeSuffix("\r"))
            }
            referenceLine = true
        } else {
            if (referenceLine && text.isNotEmpty()) text.append(if (before.startsWith("\r\n")) "\r\n" else "\n")
            if (!referenceLine || text.isNotEmpty()) text.append(before)
            text.append(if (matches.firstOrNull()?.range?.first == 0 && line.startsWith('@')) visible.removePrefix(" ") else visible)
            referenceLine = false
        }
    }
    if (!referenceLine) text.append(normalized.substring(lastEnd))
    return HistoryAttachmentPresentation(text.toString(), attachments)
}

internal fun safeHistoryMessagePresentation(role: String, text: String): HistoryAttachmentPresentation =
    // "(empty)" is Hermes' own placeholder for a reply with no text (agent/turn_empty_response.py); it says nothing to the owner.
    if (role == "assistant" && (text.trimStart().startsWith("Operation interrupted:") || text.trim() == "(empty)")) HistoryAttachmentPresentation("", emptyList())
    else if (role == "user") historyAttachmentPresentation(text) else HistoryAttachmentPresentation(text, emptyList())

internal fun safeHistoryMessageText(role: String, text: String): String = safeHistoryMessagePresentation(role, text).text

internal fun stoppedMessageMarker(role: String, text: String, interrupted: Boolean): String? =
    "Stopped".takeIf { role == "assistant" && (interrupted || text.trimStart().startsWith("Operation interrupted:")) }

internal fun imageMimeType(value: String): Boolean = value.substringBefore(';').trim().startsWith("image/", ignoreCase = true)

internal data class BackgroundActivitySummary(
    val agents: Int = 0,
    val processes: Int = 0,
    val available: Boolean = true,
    val items: List<BackgroundActivityItem> = emptyList(),
    // The runtime this chat's rows were listed under; Stop needs it and a fresh sheet already has it.
    val runtimeSessionId: String = "",
    // The first read, reconnect or a queued follow-up is still pending.
    val checking: Boolean = false,
) {
    val active get() = agents > 0 || processes > 0 || items.any { it.status == "Status unknown" }
    val working get() = available && (agents > 0 || processes > 0)
    val displayAlpha get() = if (available) 1f else .72f
}

/** The background line's fixed texts, which reach uiText through [backgroundActivityStatus]. Each count sits inside its own template as {0}. */
internal val BackgroundActivityStrings = listOf(
    "{0} running", "Checking", "Can't check now",
)

/** [text] translates one of [BackgroundActivityStrings] whole. */
internal fun backgroundActivityStatus(activity: BackgroundActivitySummary, text: (String) -> String = { it }): String {
    val count = activity.agents + activity.processes
    return when {
        activity.checking -> text("Checking")
        !activity.available -> text("Can't check now")
        count > 0 -> text("{0} running").replace("{0}", "$count")
        else -> ""
    }
}

internal fun sessionScopedSubagentCount(sessionRoster: JSONObject): Int =
    sessionRoster.rows("subagents").filter { it.string("status") in setOf("running", "queued") }
        .map { it.string("subagent_id") }.filter(String::isNotBlank).distinct().size

internal data class BackgroundActivityItem(val id: String, val kind: String, val title: String, val status: String, val elapsedSeconds: Long? = null,
    val parentId: String = "", val lastTool: String = "", val steps: Int = 0, val startedAtSeconds: Long? = null,
    val outputTail: String = "", val acceptingSteer: Boolean = false, val eventRevision: Long = 0, val filesWritten: List<String> = emptyList(), val turnAdmissionId: String = "", val terminalClosed: Boolean = false) {
    val running get() = status in setOf("Running", "Queued")
}

/** The stored user row names the turn admission Hermes gave it; an older row with none claims no later turn. */
internal fun turnAdmissionForMessage(rows: List<JSONObject>, index: Int): String {
    if (rows.isEmpty()) return ""
    for (at in index.coerceAtMost(rows.lastIndex) downTo 0) {
        val row = rows[at]
        if (row.string("role") == "user") return row.string("platform_message_id").takeIf(String::isNotBlank).orEmpty()
    }
    return ""
}

/** A message row's background work. With none, the one shared empty list, so the row is skipped. */
internal fun rowTurnActivity(items: List<BackgroundActivityItem>, rows: List<JSONObject>, index: Int): List<BackgroundActivityItem> =
    if (items.isEmpty()) emptyList() else turnActivityItems(items, turnAdmissionForMessage(rows, index))

/** Only this turn's helpers and processes, with helpers first so the parent turn reads from delegation to cards. */
internal fun turnActivityItems(items: List<BackgroundActivityItem>, admissionId: String): List<BackgroundActivityItem> {
    if (admissionId.isBlank()) return emptyList()
    val matching = items.filter { it.turnAdmissionId == admissionId }.distinctBy { it.id }
    return matching.filter { it.id.startsWith("agent:") } + matching.filter { it.id.startsWith("process:") }
}

/** Only known tools become descriptions; unknown tool ids stay private and readable. The words are the tool cards' and approvals' own. */
internal fun backgroundHelperAction(tool: String): String = when (val name = tool.lowercase()) {
    "web_search" -> "Searching the web"
    "read_file" -> "Reading files..."
    "search_files" -> "Searching..."
    "browser_exec", "browser_cdp", "browser_dialog", "browser_vault" -> "Using the browser"
    else -> toolPlainNames[name] ?: if (name.startsWith("kanban_")) "Kanban" else "Working..."
}

/** Applies only Hermes' scoped helper events; an unrecognised terminal status stays unknown. */
internal fun backgroundHelperEvent(previous: BackgroundActivitySummary, event: JSONObject, nowSeconds: Long = System.currentTimeMillis() / 1000): BackgroundActivitySummary {
    val id = event.string("subagent_id").takeIf(String::isNotBlank) ?: return previous
    val type = event.string("event")
    if (type !in setOf("subagent.spawn_requested", "subagent.start", "subagent.tool", "subagent.thinking", "subagent.progress", "subagent.complete")) return previous
    val key = "agent:$id"
    val old = previous.items.firstOrNull { it.id == key }
    val status = when (type) {
        "subagent.spawn_requested" -> "Queued"
        "subagent.complete" -> when (event.string("status")) {
            "completed" -> "Completed"
            "failed", "error", "timeout" -> "Failed"
            "interrupted", "cancelled", "killed" -> "Cancelled"
            else -> "Status unknown"
        }
        else -> "Running"
    }
    val ended = type == "subagent.complete"
    val took = if (!ended) null else (event.opt("duration_seconds") as? Number)?.toLong()?.takeIf { it >= 0 } ?: old?.startedAtSeconds?.let { (nowSeconds - it).coerceAtLeast(0) }
    val row = BackgroundActivityItem(key, "Helper task", event.string("goal").ifBlank { old?.title.orEmpty() }, status,
        took ?: old?.elapsedSeconds, event.string("parent_id").ifBlank { old?.parentId.orEmpty() },
        event.string("tool_name").ifBlank { old?.lastTool.orEmpty() },
        (event.opt("tool_count") as? Number)?.toInt()?.coerceAtLeast(0) ?: old?.steps ?: 0,
        old?.startedAtSeconds ?: nowSeconds.takeIf { rowStartsClock(type) },
        outputTail = if (ended) event.string("summary").takeLast(32_768) else old?.outputTail.orEmpty(),
        acceptingSteer = (event.opt("accepting_steer") as? Boolean) ?: old?.acceptingSteer ?: false,
        eventRevision = (old?.eventRevision ?: 0) + 1,
        filesWritten = event.optJSONArray("files_written")?.let { files ->
            (0 until files.length()).mapNotNull { i -> (files.opt(i) as? String)?.takeIf { it.isNotBlank() && it.length <= 1024 } }.distinct().take(32)
        } ?: old?.filesWritten.orEmpty(),
        turnAdmissionId = event.string("turn_admission_id").ifBlank { old?.turnAdmissionId.orEmpty() })
    return previous.copy(agents = (previous.agents + (if (row.running) 1 else 0) - (if (old?.running == true) 1 else 0)).coerceAtLeast(0),
        items = previous.items.filterNot { it.id == key } + row)
}

/** Hermes' process events update only the process they name; unmatched events cannot create one. */
internal fun backgroundProcessEvent(previous: BackgroundActivitySummary, event: JSONObject): BackgroundActivitySummary {
    val type = event.string("event")
    if (type !in setOf("agent.terminal.output", "terminal.close")) return previous
    val id = event.string("process_id").takeIf(String::isNotBlank) ?: return previous
    val old = previous.items.firstOrNull { it.id == "process:$id" } ?: return previous
    val updated = when (type) {
        "agent.terminal.output" -> old.copy(outputTail = (old.outputTail + event.string("chunk")).takeLast(32_768), terminalClosed = false,
            turnAdmissionId = event.string("turn_admission_id").ifBlank { old.turnAdmissionId })
        else -> old.copy(terminalClosed = true, turnAdmissionId = event.string("turn_admission_id").ifBlank { old.turnAdmissionId })
    }
    return previous.copy(items = previous.items.map { if (it.id == old.id) updated else it })
}

private fun rowStartsClock(type: String) = type in setOf("subagent.start", "subagent.tool", "subagent.thinking", "subagent.progress")

internal fun backgroundElapsedLabel(item: BackgroundActivityItem, nowSeconds: Long): String? {
    val seconds = item.startedAtSeconds?.let { (nowSeconds - it).coerceAtLeast(0) } ?: item.elapsedSeconds ?: return null
    return formatCallDuration(seconds)
}

/** One row's Stop as the RPC Hermes answers: a process this chat owns (`process.kill`) or one of its background agents (`subagent.interrupt`). */
internal data class BackgroundStopRequest(val method: String, val params: JSONObject)

// Decoded at runtime so R8 cannot fold the JSON-RPC verb back into a literal DEX string.
internal val PROCESS_KILL_METHOD: String = String(java.util.Base64.getDecoder().decode("cHJvY2Vzcy5raWxs"), Charsets.UTF_8)
internal val SUBAGENT_INTERRUPT_METHOD: String = String(java.util.Base64.getDecoder().decode("c3ViYWdlbnQuaW50ZXJydXB0"), Charsets.UTF_8)

/** Null for a finished row or an id this app cannot stop: those rows carry no Stop action, and a queued agent has not started to cancel. */
internal fun backgroundStopRequest(item: BackgroundActivityItem, runtimeSessionId: String, profile: String): BackgroundStopRequest? {
    if (item.status != "Running" || runtimeSessionId.isBlank()) return null
    val id = item.id.substringAfter(':', "")
    if (id.isBlank()) return null
    val params = JSONObject().put("session_id", runtimeSessionId).put("profile", profile)
    return when {
        item.id.startsWith("process:") -> BackgroundStopRequest(PROCESS_KILL_METHOD, params.put("process_id", id))
        item.id.startsWith("agent:") -> BackgroundStopRequest(SUBAGENT_INTERRUPT_METHOD, params.put("subagent_id", id))
        else -> null
    }
}

/** Hermes' own answer, not the request having left: the kill receipt's status, or the child interrupt's `found`. */
internal fun backgroundStopAccepted(method: String, result: JSONObject): Boolean = when (method) {
    PROCESS_KILL_METHOD -> result.string("status") in setOf("killed", "already_exited", "not_found")
    SUBAGENT_INTERRUPT_METHOD -> result.optBoolean("found")
    else -> false
}

/** Hermes' own answer that the target is no longer live: a child that ended before the interrupt is found=false, not a refusal. */
internal fun backgroundStopAlreadyGone(method: String, result: JSONObject): Boolean =
    method == SUBAGENT_INTERRUPT_METHOD && !result.optBoolean("found")


/** The honest failure: the row keeps its running status, so this says the work was not confirmed gone. */
internal fun backgroundStopFailureMessage(item: BackgroundActivityItem): String =
    if (item.id.startsWith("agent:")) "Couldn't stop this agent. It may still be running."
    else "Couldn't stop this process. It may still be running."

/** Both legacy runtimes and canonical owners publish the stored key in this read-only inventory. */
internal fun backgroundActivityRuntime(inventory: JSONObject?, storedSessionId: String): String? {
    if (storedSessionId.isBlank() || inventory?.optJSONArray("sessions") == null) return null
    val matches = inventory.rows("sessions").filter { it.opt("session_key") == storedSessionId }
    val row = matches.singleOrNull() ?: return null
    val runtime = (row.opt("id") as? String)?.takeIf(String::isNotBlank) ?: return null
    if (inventory.rows("sessions").count { it.opt("id") == runtime } != 1) return null
    return runtime
}

internal fun conversationBackgroundActivity(roster: JSONObject?, processes: JSONObject?, nowSeconds: Long = System.currentTimeMillis() / 1000): BackgroundActivitySummary {
    fun elapsed(row: JSONObject, startField: String, endField: String, running: Boolean): Long? {
        val start = (row.opt(startField) as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0 } ?: return null
        val end = if (running) nowSeconds.toDouble() else (row.opt(endField) as? Number)?.toDouble()?.takeIf { it.isFinite() && it > 0 } ?: return null
        return (end - start).takeIf { it >= 0 && it < Long.MAX_VALUE.toDouble() }?.toLong()
    }
    fun status(value: String) = when (value) {
        "queued" -> "Queued"
        "running" -> "Running"
        "completed" -> "Completed"
        "failed", "error", "timeout" -> "Failed"
        "interrupted", "cancelled", "killed" -> "Cancelled"
        else -> "Status unknown"
    }
    val agents = roster?.rows("subagents").orEmpty().mapNotNull { row ->
        val id = row.string("subagent_id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val state = status(row.string("status"))
        BackgroundActivityItem("agent:$id", "Helper task", row.string("goal"), state, elapsed(row, "started_at", "completed_at", state in setOf("Running", "Queued")),
            row.string("parent_id"), row.string("last_tool"), row.optInt("tool_count").coerceAtLeast(0),
            (row.opt("started_at") as? Number)?.toLong()?.takeIf { it > 0 },
            acceptingSteer = row.optBoolean("accepting_steer"), turnAdmissionId = row.string("turn_admission_id"))
    }.distinctBy { it.id }
    val delegations = roster?.rows("delegations").orEmpty().mapNotNull { row ->
        val id = row.string("delegation_id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val state = status(row.string("status")).let { if (it == "Status unknown") "Failed" else it }
        BackgroundActivityItem("delegation:$id:${row.optInt("task_index")}", "Helper task", row.string("goal"), state, elapsed(row, "dispatched_at", "completed_at", state in setOf("Running", "Queued")),
            turnAdmissionId = row.string("turn_admission_id"))
    }.distinctBy { it.id }
    val jobs = processes?.rows("processes").orEmpty().mapNotNull { row ->
        val id = row.string("session_id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val state = if (row.string("status") == "exited") when {
            row.string("completion_reason") == "killed" -> "Stopped"
            row.string("completion_reason") in setOf("cancelled", "interrupted", "stopped") -> "Cancelled"
            row.opt("exit_code") is Number -> if (row.optInt("exit_code") == 0) "Completed" else "Failed"
            else -> "Ended"
        } else status(row.string("status"))
        val duration = elapsed(row, "started_epoch", "exited_at", state in setOf("Running", "Queued"))
            ?: (row.opt("uptime_seconds") as? Number)?.toLong()?.takeIf { it >= 0 }
        val started = (row.opt("started_epoch") as? Number)?.toLong()?.takeIf { it > 0 }
            ?: duration?.takeIf { it <= nowSeconds }?.let { nowSeconds - it }
        BackgroundActivityItem("process:$id", "Background process", row.string("command"), state, duration,
            startedAtSeconds = started, outputTail = row.string("output_tail").takeLast(32_768), turnAdmissionId = row.string("turn_admission_id"))
    }.distinctBy { it.id }
    val items = agents + delegations + jobs
    val valid = roster?.optJSONArray("subagents") != null && processes?.optJSONArray("processes") != null && items.none { it.status == "Status unknown" } &&
        agents.size == roster.getJSONArray("subagents").length() && jobs.size == processes.getJSONArray("processes").length() &&
        delegations.size == (roster.optJSONArray("delegations")?.length() ?: 0)
    return BackgroundActivitySummary(agents = sessionScopedSubagentCount(roster ?: JSONObject()) + delegations.count { it.running }, processes = jobs.count { it.running }, available = valid, items = items)
}

/** A missing row proves only that it is no longer listed; a failed read proves no completion. */
internal fun reconcileBackgroundActivity(previous: BackgroundActivitySummary, current: BackgroundActivitySummary): BackgroundActivitySummary {
    if (!current.available && current.items.isEmpty()) return previous.copy(available = false, checking = current.checking)
    val knownIds = current.items.mapTo(mutableSetOf()) { it.id }
    val previousItems = previous.items.filter { it.id !in knownIds }.map { item ->
        if (item.running || item.status == "Status unknown") item.copy(status = if (current.available) "No longer listed" else "Status unknown") else item
    }
    val merged = current.items.map { item ->
        val old = previous.items.firstOrNull { it.id == item.id }
        if (old == null) item else item.copy(
            filesWritten = item.filesWritten.ifEmpty { old.filesWritten },
            turnAdmissionId = item.turnAdmissionId.ifBlank { old.turnAdmissionId },
            outputTail = item.outputTail.ifBlank { old.outputTail },
            terminalClosed = old.terminalClosed,
        )
    }
    return current.copy(items = merged + previousItems.takeLast(20),
        runtimeSessionId = current.runtimeSessionId.ifBlank { previous.runtimeSessionId })
}

/** The sheet after Hermes' own stop receipt: the row leaves Running now, and the next background poll settles its final words. */
internal fun backgroundActivityAfterStop(previous: BackgroundActivitySummary, item: BackgroundActivityItem, method: String, result: JSONObject): BackgroundActivitySummary {
    val status = when {
        method == PROCESS_KILL_METHOD && result.string("status") == "killed" -> "Stopped"
        method == SUBAGENT_INTERRUPT_METHOD && result.optBoolean("found") -> "Cancelled"
        else -> "No longer listed"
    }
    val items = previous.items.map { if (it.id == item.id) it.copy(status = status) else it }
    return previous.copy(items = items,
        agents = items.count { (it.id.startsWith("agent:") || it.id.startsWith("delegation:")) && it.running },
        processes = items.count { it.id.startsWith("process:") && it.running })
}

internal fun conversationActionLabel(action: String, pinned: Boolean, archived: Boolean): String = when {
    action == "Pin" && pinned -> "Unpin"
    action == "Archive" && archived -> "Unarchive"
    // The sheet it opens is called Tools; "Toolsets" stays the action's id.
    action == "Toolsets" -> "Tools"
    // The id the menu dispatches on stays "Compress context"; the row says what it does for the owner.
    action == "Compress context" -> "Shorten history"
    // The ids stay; a person reads chat and message.
    action == "New conversation" -> "New chat"
    action == "Delete conversation" -> "Delete chat"
    action == "Undo last turn" -> "Undo last message"
    else -> action
}

internal fun conversationMenuTitle(label: String): String = label.replaceFirstChar(Char::uppercase)

/** A chat action's form title: the label the menu shows for it, never its id ("Delete conversation" reads "Delete chat", as in the menu). */
internal fun chatActionFormTitle(action: String): String = conversationActionLabel(action, pinned = false, archived = false)

internal fun branchSessionId(response: JSONObject): String =
    response.optJSONObject("session")?.string("session_id")?.takeIf(String::isNotBlank) ?: response.string("session_id").takeIf(String::isNotBlank).orEmpty()

/** The phone's own refusal to hold a file this big. Asking again reads the same bytes, so it never gets a Retry. */
internal fun fileTooLarge(error: Throwable): Boolean =
    error is IllegalArgumentException && error.message?.contains("This file is too large to download here.") == true

internal fun fileDownloadError(error: Throwable): String = when {
    fileTooLarge(error) -> "This file is larger than the 256 MB download limit."
    error is ApiFailure && error.status == 404 -> "This file is no longer available."
    else -> "Couldn’t download this file. Check your connection and try again."
}

/**
 * A fallback for canonical desktop commands when Hermes gives no verdict. This includes TUI extras such as /logs.
 * A quick command, plugin command or skill with the same name keeps its own catalogue entry.
 */
internal val computerOnlyCommands = setOf("prompt", "worktree", "backup", "statusbar", "battery", "timestamps", "verbose", "focus", "indicator", "palette", "quit", "wake", "pet", "hatch",
    "copy", "paste", "image", "browser", "skin", "density", "mouse", "mcp", "logs")
/** A command's report shown whole, in a dialog the person closes: [title] is the command as typed ("/context"), [text] Hermes' Markdown. */
internal data class CommandReport(val title: String, val text: String)
/** About two lines of a notice: a longer report, or one of several lines, opens whole in the report dialog instead of a notice that closes by itself. */
internal const val CommandNoticeMaxChars = 120
internal fun commandReportIsLong(output: String): Boolean = output.trim().let { '\n' in it || it.length > CommandNoticeMaxChars }
/** A short report as a notice, which draws no Markdown: Hermes' bold, code and heading marks are dropped, the words kept. */
internal fun commandNoticeText(output: String): String = output.replace(Regex("\\*\\*|__|`"), "").replace(Regex("(?m)^#+\\s+"), "").trim()
/** A command that ran empties the composer when it still holds that command, as typed or as the list inserts it ("/status "); other words stay. */
internal fun commandRanClearsDraft(draft: String, command: String): Boolean = draft.isNotBlank() && draft.trim() == command.trim()

/**
 * What a typed command asks the phone to do, read from Hermes' answer to slash.exec / command.dispatch: `_prompt_builtin` (/learn, /plan,
 * /init), `_dispatch_skill` and `_dispatch_bundle` return a `send` / `skill` whose `message` is the turn; `_cmd_goal` adds a notice, and a
 * resume has `display` "/goal resume"; `/undo` returns `prefill`; a quick command's alias returns `alias`; everything else printed it.
 * A `send` / `skill` `message` is model-facing scaffolding, so a UI shows `display` (or the command as typed), never it
 * (tui_gateway/methods_tools.py:604, apps/desktop .../use-prompt-actions/slash.ts:201-205,471-496).
 */
internal sealed interface SlashDispatch {
    /** Send [message] as this chat's next turn; its bubble shows [display], and [notice] is Hermes' own line beside it. */
    data class Send(val message: String, val display: String, val notice: String = "", val goalResume: String = "") : SlashDispatch
    /** Put [text] in the composer instead of sending it. */
    data class Fill(val text: String, val notice: String = "") : SlashDispatch
    /** Run [target] once, with the same words. */
    data class Again(val target: String) : SlashDispatch
    /** What the command printed. */
    data class Report(val output: String) : SlashDispatch
}

internal fun slashDispatch(result: JSONObject, typed: String): SlashDispatch {
    val dispatch = result.optJSONObject("dispatch")?.takeIf { result.has("control") } ?: result
    return when (dispatch.string("type")) {
        "send", "skill" -> dispatch.string("message").trim().takeIf(String::isNotEmpty)?.let { message ->
            SlashDispatch.Send(message, dispatch.string("display").trim().ifBlank { typed.trim() }, dispatch.string("notice"),
                result.string("goal_resume").ifBlank { dispatch.string("goal_resume") })
        } ?: SlashDispatch.Report(dispatch.string("output", dispatch.string("notice")))
        "prefill" -> SlashDispatch.Fill(dev.hermes.android.core.shownUserText(dispatch.string("message")), dispatch.string("notice"))
        "alias" -> SlashDispatch.Again(dispatch.string("target"))
        else -> SlashDispatch.Report(dispatch.string("output", dispatch.string("notice")))
    }
}

/**
 * Hermes' built-ins that only build the next turn's text (`_prompt_builtin` for /learn, /plan, /init; `_cmd_queue`; `_cmd_goal`), so a phone
 * may run one while a reply runs and let its message wait in the box. A skill or bundle is the same by construction: the catalog row carries
 * `skill` (tui_gateway/command_discovery.py:223-269). Everything else changes the running chat — /undo rewinds before it answers `prefill`,
 * /retry rewinds, /compress rewrites the context — so it keeps today's wait.
 */
internal val messageBuildingCommands = setOf("plan", "learn", "init", "queue", "goal")

private val busyRefusedBuilders = setOf("plan", "learn", "init")
private val busyLoopControls = setOf("", "status", "pause", "resume", "stop", "clear", "cancel", "off", "help", "--help", "-h")
internal fun commandRefusedWhileBusy(name: String, argument: String): Boolean =
    name in busyRefusedBuilders || name == "loop" && argument.trim().lowercase() !in busyLoopControls

// hermes_cli/goal_command.py is_goal_control matches clear, stop and done only as whole arguments.
private val goalResumeVerbs = setOf("resume", "continue", "unpause")
private val goalControlVerbs = goalResumeVerbs + setOf("pause", "status", "show", "unwait", "subgoals", "wait", "gate", "add", "remove")
internal fun resumesGoal(name: String?, argument: String): Boolean =
    name == "goal" && argument.trimStart().takeWhile { !it.isWhitespace() }.lowercase() in goalResumeVerbs

internal fun clearsGoal(argument: String): Boolean {
    val words = argument.trim()
    return words.equals("clear", true) || words.equals("stop", true) || words.equals("done", true)
}

internal fun confirmedGoalClear(result: JSONObject): Boolean = !result.optBoolean("error") &&
    (result.optJSONObject("control")?.let { it.has("goal") && it.isNull("goal") }
        ?: (result.string("type") == "exec" && result.string("output").trim() in setOf("✓ Goal cleared.", "No active goal.")))

internal fun isGoalControl(argument: String): Boolean {
    val words = argument.trim()
    return words.isEmpty() || clearsGoal(words) ||
        words.takeWhile { !it.isWhitespace() }.lowercase() in goalControlVerbs
}

internal fun commandBuildsMessage(name: String, catalog: List<JSONObject>, argument: String = ""): Boolean {
    val key = name.removePrefix("/").trim()
    if (key.isBlank() || key.equals("goal", true) && isGoalControl(argument)) return false
    // While the list is missing its built-in names still go (knownSlashCommandNames), so what they are is known without a row too
    // (an own command under such a name reads as the built-in until the list is back: only its row says `own`).
    val row = catalog.firstOrNull { it.string("name").removePrefix("/").trim().equals(key, ignoreCase = true) }
        ?: return catalog.isEmpty() && key.lowercase() in messageBuildingCommands
    return row.optBoolean("skill") || !row.optBoolean("own") && key.lowercase() in messageBuildingCommands
}

/**
 * [words] start with a command a private chat neither offers nor starts, because it keeps what was said: Hermes saves a background run (`/bg`, `/background`
 * on older Hermes) as an ordinary chat of its own, and `/learn` and `/refine` write into a skill or its memory. A `/loop` that starts one counts, and so does
 * the owner's own shortcut to one, which [catalog] describes as "alias → /learn" unless they gave it words of their own.
 */
internal fun keepsWhatWasSaid(words: String, catalog: List<JSONObject> = emptyList()): Boolean {
    val text = replyQuoteBody(words).trimStart()
    // Hermes reads "/learn@name" as /learn.
    val name = text.drop(1).takeWhile { !it.isWhitespace() && it != '@' }.lowercase()
    if (!text.startsWith('/') || name.isEmpty()) return false
    if (name in setOf("bg", "background", "learn", "refine")) return true
    if (name == "loop") return keepsWhatWasSaid("/" + text.drop(1).substringAfter('/', ""), catalog)
    val row = catalog.firstOrNull { it.string("name").removePrefix("/").equals(name, ignoreCase = true) }
    val canonical = row?.string("canonical").orEmpty()
    if (canonical.isNotEmpty() && canonical != name) return keepsWhatWasSaid("/$canonical " + nativeSlashArgument(text), catalog)
    val described = row?.string("description").orEmpty()
    return described.startsWith("alias → ") && keepsWhatWasSaid("/" + described.removePrefix("alias → ").trim().removePrefix("/"))
}
internal fun offeredCommands(commands: List<JSONObject>, privateChat: Boolean): List<JSONObject> =
    if (!privateChat) commands else commands.filterNot { keepsWhatWasSaid("/" + it.string("name").removePrefix("/"), listOf(it)) }

/** A typed `/name` that Hermes' catalog lists but the phone leaves out: it is answered on the phone and never sent to the model as a message. */
internal fun phoneHiddenCommand(draft: String, catalog: List<JSONObject>): Boolean {
    val name = draft.takeIf { it.startsWith('/') }?.drop(1)?.takeWhile { !it.isWhitespace() }?.takeIf(String::isNotBlank) ?: return false
    return catalog.any { it.string("name").removePrefix("/").trim().equals(name, ignoreCase = true) && it.phoneHidden() }
}

internal fun phoneCommandAction(name: String, catalog: List<JSONObject>): String? {
    val key = name.removePrefix("/").lowercase()
    val row = catalog.firstOrNull { it.string("name").removePrefix("/").equals(key, true) }
    val action = if (key in setOf("history", "new", "branch", "undo", "retry")) key else {
        if (row?.optBoolean("own") == true || row?.optBoolean("skill") == true) return null
        row?.string("canonical").orEmpty().ifBlank { key }
    }
    return when (action) {
        "new", "reset", "clear" -> "New conversation"
        "branch", "fork" -> "Branch"
        "compress" -> "Shorten history"
        "retry" -> "Try again"
        "history", "sessions" -> "History"
        "stop" -> "Stop reply"
        "undo" -> "Undo last turn"
        else -> null
    }
}

private fun JSONObject.phoneHidden(): Boolean {
    val canonical = string("canonical").ifBlank { string("name") }.removePrefix("/").trim().lowercase()
    return !optBoolean("own") && !optBoolean("skill") && phoneCommandAction(canonical, emptyList()) == null &&
        !optBoolean("runs", canonical != "redraw" && canonical !in computerOnlyCommands)
}

/**
 * The commands the phone offers. Each keeps its name; its description is what a person reads: [slashCommandText]. A built-in is left out when it
 * works only on a computer or Hermes marked it `runs` false (a shared gateway does not run it for a phone); the owner's own commands always stay.
 */
internal fun mobileSlashCommands(commands: List<JSONObject>): List<JSONObject> = commands.filterNot { it.phoneHidden() }.map { command ->
    val text = slashCommandText(command.string("name"), command.string("description"), own = command.optBoolean("own"))
    if (text == command.string("description")) command else JSONObject(command.toString()).put("description", text)
}

/**
 * The built-in names the phone still knows when the catalog's read failed ([slashCommandTexts] holds every one Hermes offers a client): a command typed then
 * goes to Hermes instead of being held back, with the same computer-only ones left out as a read list leaves out, and in a private chat the same ones a read
 * list leaves out there ([offeredCommands]) - a failed list must not offer what a present one would take away.
 */
internal fun knownSlashCommandNames(privateChat: Boolean = false): List<String> = slashCommandTexts.keys.filterNot { name ->
    name in computerOnlyCommands || privateChat && keepsWhatWasSaid("/$name")
}.map { "/$it" }

/**
 * Short user text for every built-in command of Hermes' registry that its command catalog offers to a client (the catalog leaves out the
 * gateway-only ones: start, topic, approve, deny, sethome, commands, restart, platform). Only commands the owner wrote
 * (quick commands, plugin commands, skills) keep Hermes' own words.
 */
internal val slashCommandTexts = mapOf(
    "new" to "New chat", "reset" to "New chat", "clear" to "Start fresh", "history" to "Show history", "save" to "Export chat",
    "retry" to "Try again", "undo" to "Undo last message", "rewind" to "Return to an earlier prompt", "title" to "Rename chat", "branch" to "Branch chat", "fork" to "Branch chat",
    "compress" to "Shorten history", "stop" to "Stop reply", "status" to "Show status", "model" to "Change model", "usage" to "Show usage",
    "help" to "Show commands", "queue" to "Queue a message", "discard" to "Recover a lost turn", "pause" to "Pause new work", "background" to "Run in background", "bg" to "Run in background", "reasoning" to "Set reasoning level",
    "skills" to "Browse skills", "tools" to "Choose tools",
    "prompt" to "Write a prompt in your editor", "handoff" to "Hand off to a messaging app", "worktree" to "Manage git worktrees",
    "backup" to "Back up a profile", "rollback" to "Restore a saved checkpoint", "snapshot" to "Save or restore a snapshot", "export" to "Export a profile", "import" to "Import a profile",
    "btw" to "Ask a side question", "agents" to "Show active agents", "journey" to "Open the learning timeline", "steer" to "Change the reply now",
    "goal" to "Set a standing goal", "heartbeat" to "Repeat a prompt when idle", "refine" to "Save lessons from this chat", "review" to "Get an independent review",
    "loop" to "Repeat a prompt on a schedule", "plan" to "Write a plan without running it", "moa" to "Ask several models at once", "subgoal" to "Refine the current goal",
    "egress" to "Show network proxy status", "context" to "Show context usage", "whoami" to "Show your command access", "profile" to "Show the active profile",
    "resume" to "Resume a saved chat", "sessions" to "Browse past chats", "config" to "Show settings", "codex-runtime" to "Switch the Codex runtime",
    "personality" to "Choose a personality", "statusbar" to "Show or hide the status bar", "battery" to "Show or hide the battery meter", "timestamps" to "Show or hide timestamps",
    "diff" to "Show code changes", "verbose" to "Change tool progress detail", "focus" to "Switch focus view", "footer" to "Show or hide the reply footer",
    "yolo" to "Skip approval prompts", "approvals" to "Set the approval mode", "fast" to "Turn fast mode on or off", "skin" to "Change the theme",
    "indicator" to "Change the busy indicator", "voice" to "Turn voice mode on or off", "wake" to "Turn the wake word on or off", "busy" to "Set how messages act while busy",
    "autoprune" to "Clean up old chats automatically", "toolsets" to "List available tools", "memory" to "Review memory changes", "bundles" to "List skill bundles",
    "pet" to "Show or hide your pet", "hatch" to "Create a new pet", "learn" to "Learn a skill from anything", "init" to "Create project instructions",
    "cron" to "Manage schedules", "suggestions" to "Review suggested automations", "blueprint" to "Set up an automation", "curator" to "Tidy up skills",
    "kanban" to "Open the task board", "reload" to "Reload environment settings", "reload-mcp" to "Reload MCP servers", "mcp" to "Manage MCP servers", "reload-skills" to "Reload skills",
    "browser" to "Connect your browser", "plugins" to "List installed plugins", "palette" to "Open the command palette", "subscription" to "Manage your plan", "billing" to "Show balance and plan",
    "login" to "Sign in to your Nous account", "topup" to "Show balance and billing", "insights" to "Show usage insights", "platforms" to "Show messaging platforms",
    "copy" to "Copy the last reply", "paste" to "Attach a clipboard image", "image" to "Attach an image", "update" to "Update Hermes",
    "version" to "Show the Hermes version", "debug" to "Share a debug report", "quit" to "Exit", "density" to "Switch compact view",
    "logs" to "Show recent logs", "mouse" to "Set mouse tracking",
)

/** The fixed texts the command rows show through uiText: each short text above. */
internal val SlashCommandStrings: List<String> = slashCommandTexts.values.distinct()

private val openParenthetical = Regex("""\s*\([^)]*$""")
private val commandUsage = Regex("""\busage\s*:\s*(?=[/<\[])|(?<![\p{L}\p{N}_-])--(?=\p{L})""", RegexOption.IGNORE_CASE)
private val commandArgument = """(?:--\p{L}[\p{L}\p{N}_-]*|<[^<>]+>|\[[^\[\]]+\])"""
private val commandArguments = """$commandArgument(?:[\s,|]+$commandArgument)*[\s,|]*"""
private val ownUsage = """usage\s*:\s*(?:/[\w-]+(?::[\w-]+)*(?:[\s,|]+$commandArguments)?|$commandArguments)"""
private val ownCommandSuffix = Regex("""\s*\(\s*$ownUsage\s*\)\s*$|(?<!\S)(?:$ownUsage|$commandArguments)\s*$""", RegexOption.IGNORE_CASE)
private val bareCommand = Regex("""\s*/[\w-]+(?:\s+(?:\[[^\]]*]|<[^>]*>))*\s*""")

/** What a command's row says: a short text for a common command, otherwise the description before usage syntax. */
internal fun slashCommandText(name: String, description: String, own: Boolean = false): String {
    if (!own) slashCommandTexts[name.removePrefix("/").trim().lowercase()]?.let { return it }
    val syntax = (if (own) ownCommandSuffix else commandUsage).find(description)
    val text = if (syntax == null) description else {
        val prose = description.take(syntax.range.first)
        val introduction = if (own) prose else openParenthetical.replace(prose, "")
        introduction.trimEnd().trimEnd('-', ':', ';', ',', '…')
    }
    return if (bareCommand.matches(text)) "" else HistoryWhitespace.replace(text, " ").trim()
}

/** Ignore text field blur/disposal callbacks after its conversation stops accepting edits. */
internal fun acceptsComposerEdit(client: Any?, currentClient: Any?, scope: Any?, currentScope: Any?): Boolean =
    client === currentClient && scope == currentScope

/** The title of the group that has no heading: the destructive one, drawn last behind a divider and in red. */
internal const val ConversationDestructiveGroup = ""

/** The chat menu's daily items under one heading, then the destructive group without a heading; model and reasoning live on the composer, and the rarer actions sit under More. */
internal val conversationActionGroups = linkedMapOf(
    "Conversation" to listOf("New conversation", "Rename", "Pin", "Archive", "Branch"),
    ConversationDestructiveGroup to listOf("Delete conversation"),
)
internal val conversationMoreActions = listOf("Toolsets", "Compress context", "Undo last turn", "Usage")
/** Rows for developers: shown under More in debug builds only. */
internal val conversationDebugActions = listOf("Copy conversation ID")

/** The chat menu's and message marker's fixed texts, which reach uiText through variables. */
internal val ConversationStrings = conversationActionGroups.keys.filter(String::isNotBlank) + conversationActionGroups.values.flatten() + conversationMoreActions + conversationDebugActions +
    listOf("Unpin", "Unarchive", "Tools", "Shorten history", "New chat", "Delete chat", "Undo last message", "Stopped") + SlashCommandStrings
