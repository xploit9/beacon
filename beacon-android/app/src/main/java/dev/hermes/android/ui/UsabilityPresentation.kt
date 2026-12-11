package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.CallSplit
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Build
import androidx.compose.material.icons.rounded.ClearAll
import androidx.compose.material.icons.rounded.DataUsage
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.FileDownload
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Layers
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Psychology
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Schedule
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Terminal
import androidx.compose.material.icons.rounded.UnfoldLess
import androidx.compose.ui.graphics.vector.ImageVector
import dev.hermes.android.BuildConfig
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.data.ApiFailure
import org.json.JSONObject

internal fun profileDisplayName(profileId: String, profiles: List<JSONObject>): String =
    profiles.firstOrNull { it.string("name") == profileId }?.string("display_name")?.trim()?.takeIf(String::isNotBlank) ?: profileId
/** A profile id as words, for a profile Hermes has no name for: "coder" reads "Coder", "my-work_2" reads "My work 2". */
internal fun readableProfileId(profileId: String): String = profileId.split('-', '_').filter(String::isNotBlank).joinToString(" ").trim().replaceFirstChar(Char::uppercase)
/**
 * The name a chat titles itself with for [profileId] (review R29 Should 1): Hermes' display name when it gives one other than the id; else, on the
 * assistant's own profile ([assistantProfile]) only, the assistant's name; else the id made readable. Never the bare id: Hermes leaves the display name
 * empty until someone renames the profile, and "default" or "coder" reads like a placeholder. Another profile's chat never claims the assistant's name.
 */
internal fun profileTitle(profileId: String, profiles: List<JSONObject>, assistantName: String, assistantProfile: String): String =
    profiles.firstOrNull { it.string("name") == profileId }?.string("display_name")?.trim()?.takeIf { it.isNotBlank() && it != profileId }
        ?: assistantName.trim().takeIf { it.isNotBlank() && profileId == assistantProfile }
        ?: readableProfileId(profileId).ifBlank { assistantName }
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
internal fun withoutHermesContextFooter(text: String): String = text.replace(hermesContextFooter, "")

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
) {
    val active get() = agents > 0 || processes > 0 || items.any { it.status == "Status unknown" }
    val working get() = agents > 0 || processes > 0
}

/** The background line's fixed texts, which reach uiText through [backgroundActivityStatus]. Each count sits inside its own template as {0}. */
internal val BackgroundActivityStrings = listOf(
    "1 agent", "{0} agents", "1 process", "{0} processes",
    "Background status unavailable",
)

/** [text] translates one of [BackgroundActivityStrings] whole. */
internal fun backgroundActivityStatus(activity: BackgroundActivitySummary, text: (String) -> String = { it }): String {
    fun count(n: Int, one: String, many: String) = if (n > 0) text(if (n == 1) one else many).replace("{0}", "$n") else null
    val counts = listOfNotNull(
        count(activity.agents, "1 agent", "{0} agents"),
        count(activity.processes, "1 process", "{0} processes"),
    )
    return when {
        counts.isNotEmpty() -> counts.joinToString(" · ")
        !activity.available -> text("Background status unavailable")
        else -> ""
    }
}

internal fun sessionScopedSubagentCount(sessionRoster: JSONObject): Int =
    sessionRoster.rows("subagents").filter { it.string("status") in setOf("running", "queued") }
        .map { it.string("subagent_id") }.filter(String::isNotBlank).distinct().size

internal data class BackgroundActivityItem(val id: String, val kind: String, val title: String, val status: String, val elapsedSeconds: Long? = null) {
    val running get() = status in setOf("Running", "Queued")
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

internal fun backgroundStopConfirmTitle(item: BackgroundActivityItem): String =
    if (item.id.startsWith("agent:")) "Stop this background agent?" else "Stop this background process?"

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
        BackgroundActivityItem("agent:$id", "Background agent", row.string("goal"), state, elapsed(row, "started_at", "completed_at", state in setOf("Running", "Queued")))
    }.distinctBy { it.id }
    val delegations = roster?.rows("delegations").orEmpty().mapNotNull { row ->
        val id = row.string("delegation_id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val state = status(row.string("status"))
        BackgroundActivityItem("delegation:$id:${row.optInt("task_index")}", "Handed-off task", row.string("goal"), state, elapsed(row, "dispatched_at", "completed_at", state in setOf("Running", "Queued")))
    }.distinctBy { it.id }
    val jobs = processes?.rows("processes").orEmpty().mapNotNull { row ->
        val id = row.string("session_id").takeIf(String::isNotBlank) ?: return@mapNotNull null
        val state = if (row.string("status") == "exited") when {
            row.string("completion_reason") == "killed" -> "Stopped"
            row.string("completion_reason") in setOf("cancelled", "interrupted", "stopped") -> "Cancelled"
            row.opt("exit_code") is Number -> if (row.optInt("exit_code") == 0) "Completed" else "Failed"
            else -> "Status unknown"
        } else status(row.string("status"))
        val duration = elapsed(row, "started_epoch", "exited_at", state in setOf("Running", "Queued"))
            ?: (row.opt("uptime_seconds") as? Number)?.toLong()?.takeIf { it >= 0 }
        BackgroundActivityItem("process:$id", "Background process", row.string("command"), state, duration)
    }.distinctBy { it.id }
    val items = agents + delegations + jobs
    val valid = roster?.optJSONArray("subagents") != null && processes?.optJSONArray("processes") != null && items.none { it.status == "Status unknown" } &&
        agents.size == roster.getJSONArray("subagents").length() && jobs.size == processes.getJSONArray("processes").length() &&
        delegations.size == (roster.optJSONArray("delegations")?.length() ?: 0)
    return BackgroundActivitySummary(agents = sessionScopedSubagentCount(roster ?: JSONObject()) + delegations.count { it.running }, processes = jobs.count { it.running }, available = valid, items = items)
}

/** A missing row proves only that it is no longer listed; a failed read proves no completion. */
internal fun reconcileBackgroundActivity(previous: BackgroundActivitySummary, current: BackgroundActivitySummary): BackgroundActivitySummary {
    val knownIds = current.items.mapTo(mutableSetOf()) { it.id }
    val previousItems = previous.items.filter { it.id !in knownIds }.map { item ->
        if (item.running || item.status == "Status unknown") item.copy(status = if (current.available) "No longer listed" else "Status unknown") else item
    }
    return current.copy(items = current.items + previousItems.takeLast(20),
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

/** The chat actions that open a confirm form from the chat's menu (ChatScreen `chatAction`). */
internal val ChatActionFormKeys = listOf("Rename", "Branch", "Undo last turn", "Delete conversation")
/** A chat action's form title: the label the menu shows for it, never its id ("Delete conversation" reads "Delete chat", as in the menu). */
internal fun chatActionFormTitle(action: String): String = conversationActionLabel(action, pinned = false, archived = false)

internal fun branchSessionId(response: JSONObject): String =
    response.optJSONObject("session")?.string("session_id")?.takeIf(String::isNotBlank) ?: response.string("session_id").takeIf(String::isNotBlank).orEmpty()

internal fun fileDownloadError(error: Throwable): String = when {
    error is IllegalArgumentException && error.message?.contains("This file is too large to download here.") == true -> "This file is larger than the 256 MB download limit."
    error is ApiFailure && error.status == 404 -> "This file is no longer available."
    else -> "Couldn’t download this file. Check your connection and try again."
}

private val terminalOnlyCommand = Regex("(?:\\bcli|\\bterminal)[ -]only\\b|terminal drift|terminal ui", RegexOption.IGNORE_CASE)
// shortcut: Hermes exposes no per-client command capability, so this omits explicit terminal-only cues until it does.
/**
 * Hermes built-ins a phone cannot use: they act on the computer's terminal, editor, clipboard, window or local browser. Each is `cli_only` in Hermes' command
 * registry (hermes_cli/commands.py), except density and mouse, which are its terminal-UI extras (tui_gateway/command_discovery.py); checked at Hermes 2bd378ed.
 * Only Hermes' own entries are hidden: a quick command, plugin command or skill is marked `own` when the catalog is read and always stays listed,
 * with its own description, even when it shares one of these names.
 */
internal val computerOnlyCommands = setOf("prompt", "worktree", "backup", "statusbar", "battery", "timestamps", "verbose", "focus", "indicator", "palette", "quit", "wake", "pet", "hatch",
    "copy", "paste", "image", "browser", "skin", "density", "mouse", "mcp")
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
    data class Send(val message: String, val display: String, val notice: String = "") : SlashDispatch
    /** Put [text] in the composer instead of sending it. */
    data class Fill(val text: String, val notice: String = "") : SlashDispatch
    /** Run [target] once, with the same words. */
    data class Again(val target: String) : SlashDispatch
    /** What the command printed. */
    data class Report(val output: String) : SlashDispatch
}

internal fun slashDispatch(result: JSONObject, typed: String): SlashDispatch = when (result.string("type")) {
    "send", "skill" -> result.string("message").trim().takeIf(String::isNotEmpty)?.let { message ->
        SlashDispatch.Send(message, result.string("display").trim().ifBlank { typed.trim() }, result.string("notice"))
    } ?: SlashDispatch.Report(result.string("output", result.string("notice", "Done")))
    "prefill" -> SlashDispatch.Fill(result.string("message"), result.string("notice"))
    "alias" -> SlashDispatch.Again(result.string("target"))
    else -> SlashDispatch.Report(result.string("output", result.string("notice", "Done")))
}

/**
 * Hermes' built-ins that only build the next turn's text (`_prompt_builtin` for /learn, /plan, /init; `_cmd_queue`; `_cmd_goal`), so a phone
 * may run one while a reply runs and let its message wait in the box. A skill or bundle is the same by construction: the catalog row carries
 * `skill` (tui_gateway/command_discovery.py:223-269). Everything else changes the running chat — /undo rewinds before it answers `prefill`,
 * /retry rewinds, /compress rewrites the context — so it keeps today's wait.
 */
internal val messageBuildingCommands = setOf("plan", "learn", "init", "queue", "goal")
internal fun commandBuildsMessage(name: String, catalog: List<JSONObject>): Boolean {
    val key = name.removePrefix("/").trim()
    if (key.isBlank()) return false
    val row = catalog.firstOrNull { it.string("name").removePrefix("/").trim().equals(key, ignoreCase = true) } ?: return false
    return row.optBoolean("skill") || !row.optBoolean("own") && key.lowercase() in messageBuildingCommands
}

/** A typed `/name` that Hermes' catalog lists but the phone leaves out: it is answered on the phone and never sent to the model as a message. */
internal fun phoneHiddenCommand(draft: String, catalog: List<JSONObject>): Boolean {
    val name = draft.takeIf { it.startsWith('/') }?.drop(1)?.takeWhile { !it.isWhitespace() }?.takeIf(String::isNotBlank) ?: return false
    fun JSONObject.named() = string("name").removePrefix("/").trim().equals(name, ignoreCase = true)
    return catalog.any { it.named() } && mobileSlashCommands(catalog).none { it.named() }
}
/**
 * The commands the phone offers. Each keeps its name; its description is what a person reads: [slashCommandText]. A built-in is left out when it
 * works only on a computer or Hermes marked it `runs` false (a shared gateway does not run it for a phone); the owner's own commands always stay.
 */
internal fun mobileSlashCommands(commands: List<JSONObject>): List<JSONObject> = commands.filterNot { command ->
    val name = command.string("name").removePrefix("/").trim()
    name.equals("redraw", ignoreCase = true) || !command.optBoolean("own") && (name.lowercase() in computerOnlyCommands || !command.optBoolean("runs", true)) ||
        terminalOnlyCommand.containsMatchIn("$name ${command.string("description")}")
}.map { command ->
    val text = slashCommandText(command.string("name"), command.string("description"), own = command.optBoolean("own"))
    if (text == command.string("description")) command else JSONObject(command.toString()).put("description", text)
}

/**
 * Short user text for every built-in command of Hermes' registry that its command catalog offers to a client (the catalog leaves out the
 * gateway-only ones: start, topic, approve, deny, sethome, commands, restart, platform). Only commands the owner wrote
 * (quick commands, plugin commands, skills) keep Hermes' own words.
 */
private val slashCommandTexts = mapOf(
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

private val parenthetical = Regex("""\s*\([^()]*\)""")
private val openParenthetical = Regex("""\s*\([^)]*$""")
private val whitespaceRun = Regex("""\s+""")

/** What a command's row says: a short text for a common command, else Hermes' description without "(usage: ...)" and other parenthetical mechanics. */
internal fun slashCommandText(name: String, description: String, own: Boolean = false): String {
    if (!own) slashCommandTexts[name.removePrefix("/").trim().lowercase()]?.let { return it }
    var text = description
    // Nested or repeated groups come off from the inside out; a cut-off group at the end goes too.
    while (parenthetical.containsMatchIn(text)) text = parenthetical.replace(text, "")
    text = whitespaceRun.replace(openParenthetical.replace(text, ""), " ").trim().trimEnd('-', ':', ';', ',', '…').trim()
    return text.ifBlank { description.trim() }
}

/** The glyph in front of a command row; a command with no glyph of its own gets the terminal mark. */
internal fun slashCommandIcon(name: String): ImageVector = when (name.removePrefix("/").trim().lowercase()) {
    "new", "reset" -> Icons.Rounded.Add
    "clear" -> Icons.Rounded.ClearAll
    "history" -> Icons.Rounded.History
    "save" -> Icons.Rounded.FileDownload
    "retry" -> Icons.Rounded.Refresh
    "undo" -> Icons.AutoMirrored.Rounded.Undo
    "title" -> Icons.Rounded.Edit
    "branch", "fork" -> Icons.AutoMirrored.Rounded.CallSplit
    "compress" -> Icons.Rounded.UnfoldLess
    "stop" -> Icons.Rounded.Stop
    "status", "help" -> Icons.Rounded.Info
    "model" -> Icons.Rounded.Memory
    "usage" -> Icons.Rounded.DataUsage
    "queue" -> Icons.AutoMirrored.Rounded.PlaylistAdd
    "background" -> Icons.Rounded.Layers
    "reasoning" -> Icons.Rounded.Psychology
    "skills" -> Icons.Rounded.AutoAwesome
    "tools", "toolsets" -> Icons.Rounded.Build
    "voice" -> Icons.Rounded.RecordVoiceOver
    "profile" -> Icons.Rounded.AccountCircle
    "cron", "schedule" -> Icons.Rounded.Schedule
    else -> Icons.Rounded.Terminal
}

/** Ignore text field blur/disposal callbacks after its conversation stops accepting edits. */
internal fun acceptsComposerEdit(client: Any?, currentClient: Any?, scope: Any?, currentScope: Any?, callActiveHere: Boolean): Boolean =
    client === currentClient && scope == currentScope && !callActiveHere

/** The title of the group that has no heading: the destructive one, drawn last behind a divider and in red. */
internal const val ConversationDestructiveGroup = ""

/** The chat menu's daily items under one heading, then the destructive group without a heading; model and reasoning live on the composer, and the rarer actions sit under More. */
internal val conversationActionGroups = linkedMapOf(
    "Conversation" to listOf("New conversation", "Rename", "Pin", "Archive", "Branch"),
    ConversationDestructiveGroup to listOf("Delete conversation"),
)
/** The actions to draw in red, last in the menu. */
internal val conversationDestructiveActions: List<String> get() = conversationActionGroups[ConversationDestructiveGroup].orEmpty()
internal val conversationMoreActions = listOf("Toolsets", "Compress context", "Undo last turn", "Usage")
/** Rows for developers: shown under More in debug builds only. */
internal val conversationDebugActions = listOf("Copy conversation ID")

/** What the More submenu lists: the rarer actions, plus the developer rows when [debug]. */
internal fun conversationMoreMenu(debug: Boolean = BuildConfig.DEBUG): List<String> = conversationMoreActions + if (debug) conversationDebugActions else emptyList()

/** The chat menu's and message marker's fixed texts, which reach uiText through variables. */
internal val ConversationStrings = conversationActionGroups.keys.filter(String::isNotBlank) + conversationActionGroups.values.flatten() + conversationMoreActions + conversationDebugActions +
    listOf("Unpin", "Unarchive", "Tools", "Shorten history", "New chat", "Delete chat", "Undo last message", "Stopped") + SlashCommandStrings
