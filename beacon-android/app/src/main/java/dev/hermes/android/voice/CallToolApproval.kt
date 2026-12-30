package dev.hermes.android.voice

import dev.hermes.android.phone.joinDots
import dev.hermes.android.phone.PhoneLine
import dev.hermes.android.phone.PhoneTools
import dev.hermes.android.phone.PhoneRequestPreviewModel
import dev.hermes.android.phone.isolateBidi
import dev.hermes.android.phone.phoneRequestPreviewFromJson
import dev.hermes.android.push.boundedNotificationText
import dev.hermes.android.ui.toolApprovalDetailNames
import dev.hermes.android.ui.toolPlainNames
import org.json.JSONObject
import org.json.JSONArray

/** What a phone request's card says, already in the phone's language: the headline, who or where, more detail lines and a notes or message preview. */
data class PhoneApprovalText(val action: String, val target: String = "", val details: String = "", val preview: String = "",
    /** Seconds the card counts down before it places the call by itself; 0 means the owner must tap. Only a call can have one. */ val countdown: Int = 0,
    /** When the card was made on the phone's elapsed clock; a card never stamped, or one that waited too long to be drawn, does not count down. */ val askedAt: Long = 0,
    /** The target preview (date, alarm time or contact) the call's approval card shows, when the plugin supplies one. */
    val previewModel: PhoneRequestPreviewModel = PhoneRequestPreviewModel.None)

data class CallToolApproval(val requestId: String, val proposalId: String, val toolName: String, val arguments: String, val busy: Boolean = false, val error: String = "", val allowCall: Boolean = true, val phone: PhoneApprovalText? = null,
    /** Beacon's own phone step: the name its phone shows for the app it opens (the plugin's, never the model's); "" when unknown. */ val appLabel: String = "") {
    companion object {
        fun from(value: JSONObject): CallToolApproval {
            val request = value.getString("request_id")
            val proposal = value.getString("proposal_id")
            val name = value.getString("tool_name")
            val arguments = value.getJSONObject("arguments").toString(2)
            require(request.matches(Regex("[A-Za-z0-9_-]{1,160}")) && proposal.matches(Regex("[A-Za-z0-9_-]{32,80}")))
            require(name.isNotBlank() && name.length <= 200 && arguments.toByteArray(Charsets.UTF_8).size <= 65536)
            // Older plugins omit the field and keep offering the call-long allowance; any present value other than true withholds it.
            // Only this phone's own tools carry a card; a Hermes proposal never can, whatever its fields say.
            val card = if (name in PhoneTools.names) value.optJSONObject("phone_card")?.let {
                // The notes or message arrive whole (up to the phone tools' own bounds): a card must not hide what will be written.
                PhoneApprovalText(clipped(it.optString("action"), 300), clipped(it.optString("target"), 100), it.optString("details").take(1200), it.optString("preview").take(1000),
                    if (name == "phone_call") it.optInt("countdown").coerceIn(0, 5) else 0, it.optLong("asked_at"),
                    phoneRequestPreviewFromJson(it.optJSONObject("target_preview")))
            }?.takeIf { it.action.isNotBlank() } else null
            val app = if (name == AGENT_PHONE_TOOL) (value.opt("app_label") as? String).orEmpty().filterNot(Char::isISOControl).trim().let { clipped(it, 80) } else ""
            return CallToolApproval(request, proposal, name, arguments, allowCall = !value.has("allow_call") || value.opt("allow_call") == true, phone = card, appLabel = app)
        }

        /** [text] within [limit] characters; a cut one ends in an ellipsis, so the card never hides that there is more. */
        private fun clipped(text: String, limit: Int) = if (text.length <= limit) text else text.take(limit - 1) + "…"
    }
}

/**
 * Which approvals have a card really on screen, counted per request id (the app's dialog and the overlay can each show one). The
 * call posts a notification for every approval that has none, so an approval is never left with no card and no notification.
 */
internal class ApprovalCardsOnScreen {
    private val counts = HashMap<String, Int>()

    @Synchronized fun shown(requestId: String): Boolean = (counts[requestId] ?: 0) > 0

    /** A card of [requestId] arrived ([on]) or left. True when the request went from having no card on screen to having one, or back. */
    @Synchronized fun set(requestId: String, on: Boolean): Boolean {
        val before = counts[requestId] ?: 0
        val after = (before + if (on) 1 else -1).coerceAtLeast(0)
        if (after == 0) counts.remove(requestId) else counts[requestId] = after
        return (before > 0) != (after > 0)
    }
}

/**
 * The approval a notification should ask about: the first one still waiting that has no card on screen. Null when the card on screen
 * is the approval (the app shows its first one) or nothing waits, so no notification stands beside a card and none is missing without one.
 */
internal fun approvalNeedingNotification(approvals: List<CallToolApproval>, cardShown: (String) -> Boolean): CallToolApproval? {
    val first = approvals.firstOrNull() ?: return null
    if (cardShown(first.requestId)) return null
    return approvals.firstOrNull { !it.busy && !cardShown(it.requestId) }
}

/**
 * The owner's Approvals choice as a call's tool request carries it to Hermes: ask (Manual: every tool), changes (Auto: changes only)
 * or owner (Full access: Hermes runs it at once, no card). A phone that holds back what is personal while locked asks as Auto does.
 */
internal fun callApprovalMode(choice: dev.hermes.android.phone.ApprovalChoice, heldBack: Boolean): String = when {
    choice == dev.hermes.android.phone.ApprovalChoice.Always -> "ask"
    choice == dev.hermes.android.phone.ApprovalChoice.Never && !heldBack -> "owner"
    else -> "changes"
}

/**
 * Whether the phone answers [approval] itself (an older plugin, which still asks): the owner chose Full access in Approvals, the phone is unlocked (a change made on a
 * locked phone still needs the unlock), and it is one of Hermes' own tools. This phone's own actions keep their rules (a call still
 * waits for the tap or its countdown).
 */
internal fun approvesItself(choice: dev.hermes.android.phone.ApprovalChoice, locked: Boolean, approval: CallToolApproval): Boolean =
    choice == dev.hermes.android.phone.ApprovalChoice.Never && !locked && approval.phone == null && approval.toolName !in PhoneTools.names

/** What the approval card and the tool chip say while the phone cannot reach Hermes (contract v3 section 6: hermes_unreachable, lost_result). */
internal const val HERMES_UNREACHABLE_LINE = "Can't reach Hermes"
/** The states only the phone tells (contract v3 section 6); none of them is Hermes' answer, so none closes an approval card. */
private val PHONE_LINK_STATES = setOf("still_running", "hermes_unreachable", "lost_result")

/** Pending work shares the gateway's 64-request bound; only cosmetic recent receipts may be clipped. */
internal fun pendingCallToolApprovals(current: List<CallToolApproval>, event: JSONObject): List<CallToolApproval> = when (event.optString("type")) {
    "tool_approval" -> CallToolApproval.from(event).let { approval ->
        if (current.any { it.requestId == approval.requestId }) current.map { if (it.requestId == approval.requestId) approval else it } else current + approval
    }
    "tool_receipt" -> if (event.optString("status") in PHONE_LINK_STATES || callProposalNeedingOwnerApproval(event) != null) current
        else current.filterNot { it.requestId == event.optString("request_id") }
    else -> current
}

/** The approval card's line: while Hermes can't be reached it says so instead of a progress bar; the card itself stays until Hermes decides. */
internal fun CallToolApproval.line(unreachable: Boolean): String? = when {
    unreachable -> HERMES_UNREACHABLE_LINE
    error.isNotBlank() -> callToolApprovalErrorMessage(error)
    else -> null
}
internal fun CallToolApproval.showsProgress(unreachable: Boolean): Boolean = busy && !unreachable

internal data class CallApprovalSummary(
    val action: String,
    val target: String = "",
    val preview: String = "",
    val service: String = "",
    val fields: List<Pair<String, String>> = emptyList(),
    /** The headline as a line the card translates (Beacon's own phone step); shown instead of [action] when set. */
    val headline: PhoneLine? = null,
    /** The agent's own reason for the step, shown as "For: …". */
    val purpose: String = "",
    /** True only when [action] is a word a call may use and [target], [fields] and [preview] show every argument whole and unaltered. */
    val allArgumentsShown: Boolean = false,
    val hasDetails: Boolean = false,
)

/**
 * The title the notice, the app card and the overlay all draw: the action (a translatable headline when there is one), then the
 * service it runs in, both cleaned once in the summary. Inline so a card may pass composable `uiText`.
 */
internal inline fun CallApprovalSummary.title(text: (String) -> String): String =
    (headline?.let { PhoneLine(text(it.template), it.args).shown() } ?: text(action)) + if (service.isBlank()) "" else " · $service"

/** A control, format or line/paragraph separator: drawn as itself it can reorder a line or hide what follows it. */
internal val UNSAFE_SHOWN_CHARS = Regex("[\\p{C}\\p{Zl}\\p{Zp}]")

private val HIDDEN_CODE_POINTS = setOf(Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE).map { it.toInt() }.toSet()
private fun shownVisible(codePoint: Int) = !Character.isWhitespace(codePoint) && Character.getType(codePoint) !in HIDDEN_CODE_POINTS

/**
 * [text] with each unsafe character shown where it stands, so a card can never draw a command that reads backwards. Whole characters
 * are replaced, so emoji stay whole, and a zero-width joiner or non-joiner between two visible characters stays for emoji and Persian.
 */
internal fun shownApprovalText(text: String): String = UNSAFE_SHOWN_CHARS.replace(text) { match ->
    val at = match.range.first
    val joiner = (text[at] == '\u200C' || text[at] == '\u200D') && at > 0 && at < text.lastIndex
    val between = joiner && shownVisible(text.codePointBefore(at)) && shownVisible(text.codePointAt(at + 1))
    if (between) match.value else "\uFFFD"
}

/** The raw arguments block as a card draws it: cleaned line by line so the JSON keeps its own line breaks. */
internal fun shownApprovalArguments(arguments: String): String = arguments.lines().joinToString("\n", transform = ::shownApprovalText)

/** One line of an approval as the notice and both cards draw it: the translated label, then the value isolated (cleaned once in the summary). */
internal fun approvalLine(label: String, value: String): String {
    val shown = isolateBidi(value)
    return if (label.isBlank()) shown else label + ": " + shown
}

/** Beacon's own phone tool, as a call's request names it. */
internal const val AGENT_PHONE_TOOL = "agent_phone"

/**
 * The plain names any server's tool may borrow, because a send or a search means the same there. Nothing that a call could mistake
 * for one of Hermes' own tools is here: a terminal, a file, code and a process belong to Hermes alone.
 */
internal val sharedToolNames = setOf("send_email", "send_message", "send_gmail_message", "web_search", "search_web", "google_search", "brave_search")

/** What a call's step on Beacon's own phone will do, by its action (R3-F10): the card's headline instead of "Agent Phone". {0} is the app. */
internal val AgentPhoneStepWords: Map<String, String> = linkedMapOf(
    "task" to "Do a phone task", "status" to "Check the phone", "capture" to "Look at the screen", "tap" to "Tap", "long_press" to "Press and hold",
    "type" to "Type text", "key" to "Press a key", "swipe" to "Swipe", "open_app" to "Open {0}", "list_apps" to "List apps", "open_link" to "Open a link",
    "wait" to "Wait", "vault_list" to "Check the vault", "fill" to "Fill from the vault", "save_login" to "Save a login", "new_login" to "Make a login",
    "code" to "Enter a code",
)

private class CallToolName(rawName: String) {
    // An outside server's tool is named by everything after the server; Hermes' own tools are named plainly, so a prefixed plugin
    // tool can borrow neither their words nor their name. The tables match the exact registered name.
    private val mcp = rawName.startsWith("mcp__")
    private val server = if (mcp) rawName.removePrefix("mcp__").substringBefore("__") else ""
    private val tool = withoutNameHash(rawName, if (mcp) rawName.removePrefix("mcp__").substringAfter("__", "") else rawName)
    private val mapped = when {
        mcp -> if (rawName.length == 64 || server.isBlank()) null else toolPlainNames[tool].takeIf { tool in sharedToolNames }
        "__" in rawName -> null
        else -> toolPlainNames[rawName]
    }
    val action = mapped ?: approvalToolWords(tool).ifBlank { "Review this action" }
    val service = server.split('_').joinToString(" ") { it.replaceFirstChar { char -> char.titlecase() } }
        .let { if (it.all { c -> c in ' '..'~' }) it else shownApprovalText(it) }
    val knownDetails = mapped != null && (mcp || rawName in toolApprovalDetailNames)
}

internal fun callToolApprovalSummary(approval: CallToolApproval): CallApprovalSummary {
    // A phone request shows exactly what will run: the headline, who or where, the details and the notes or message.
    approval.phone?.let { return CallApprovalSummary(it.action, it.target, it.preview, "",
        if (it.details.isBlank()) emptyList() else listOf("" to it.details)) }
    val parsedArguments = runCatching { JSONObject(approval.arguments) }
    val arguments = parsedArguments.getOrDefault(JSONObject())
    val pathKeys = listOf("path", "file_path", "filename")
    val previewKeys = listOf("command", "cmd", "code", "content", "text", "body")
    val fieldKeys = listOf("to", "cc", "bcc", "subject", "query", "title", "name", "filename", "url")
    if (approval.toolName == AGENT_PHONE_TOOL) {
        val action = arguments.optString("action").ifBlank { if (arguments.has("task")) "task" else "" }
        AgentPhoneStepWords[action]?.let { words ->
            val app = shownApprovalText(approval.appLabel.ifBlank { arguments.optString("package") })
            val url = arguments.optString("url").takeIf(String::isNotBlank)?.let { listOf("url" to shownApprovalText(it.clipWithEllipsis(APPROVAL_FIELD_MAX))) }.orEmpty()
            return CallApprovalSummary(words.replace("{0}", app), preview = shownApprovalText(arguments.optString("task").trim().clipWithEllipsis(APPROVAL_PREVIEW_MAX)),
                fields = url, headline = PhoneLine(words, if (action == "open_app") listOf(app) else emptyList()),
                hasDetails = true, purpose = shownApprovalText(arguments.optString("purpose").trim().clipWithEllipsis(APPROVAL_FIELD_MAX)))
        }
    }
    val name = CallToolName(approval.toolName)
    val path = pathKeys.firstNotNullOfOrNull { key ->
        arguments.optString(key).takeIf(String::isNotBlank)
    }.orEmpty()
    // An empty preview is still an argument the owner has to see: a file write with nothing in it empties the file.
    val previewKey = previewKeys.firstOrNull { arguments.optString(it).isNotBlank() }
        ?: previewKeys.firstOrNull { arguments.has(it) && arguments.opt(it) is String }
    val previewText = previewKey?.let { arguments.optString(it) }?.trim()?.replace(Regex("\\s+"), " ").orEmpty()
    // A command, a note or a message is shown nearly whole and a clipped preview always says so, so nothing hides behind "Always allow".
    val previewRaw = previewText.clipWithEllipsis(APPROVAL_PREVIEW_MAX)
    val rawFields = fieldKeys.mapNotNull { key ->
        val value = arguments.opt(key).takeIf { it is String || it is Number || it is Boolean || it is JSONArray }
            // A list (several recipients) reads as the owner would write it, not as JSON.
            ?.let { if (it is JSONArray) (0 until it.length()).map { index -> it.opt(index).toString() }.filter(String::isNotBlank).joinToString(", ") else it.toString() }
            ?.takeIf(String::isNotBlank)?.clipWithEllipsis(APPROVAL_FIELD_MAX) ?: return@mapNotNull null
        key to value
    }
    val keys = arguments.keys().asSequence().toList()
    val completeArguments = parsedArguments.isSuccess &&
        keys.all { key ->
            val value = arguments.opt(key)
            when {
                key in pathKeys || key in previewKeys -> value is String && value.isNotBlank()
                key in fieldKeys -> value is String && value.isNotBlank() || value is Number || value is Boolean ||
                    value is JSONArray && value.length() > 0 && (0 until value.length()).all { (value.opt(it) is String && value.optString(it).isNotBlank()) || value.opt(it) is Number || value.opt(it) is Boolean }
                else -> false
            }
        } && keys.count { it in pathKeys } <= 1 && keys.count { it in previewKeys } <= 1 &&
        (previewKey == null || previewText.isNotBlank() && arguments.optString(previewKey).trim() == previewText) &&
        !previewRaw.endsWith('…') && rawFields.none { it.second.endsWith('…') } &&
        // Checked on the raw values, before a card isolates them: a character that could reorder or hide a line is never allowed.
        (listOf(path, previewText) + rawFields.map { it.second }).none { UNSAFE_SHOWN_CHARS.containsMatchIn(it) }
    // The tool's own values are cleaned here, once: the title and lines never clean them again, so a card keeps whole emoji.
    return CallApprovalSummary(name.action, shownApprovalText(path), shownApprovalText(previewRaw), name.service,
        rawFields.map { (key, value) -> key to shownApprovalText(value) },
        allArgumentsShown = completeArguments && name.knownDetails,
        hasDetails = approval.arguments.isNotBlank() && (parsedArguments.isFailure || arguments.length() > 0))
}

/** [name] without the 8-character hash Hermes adds when it shortens an over-long MCP name to 64 characters (tools/mcp/schema.py). */
private fun withoutNameHash(rawName: String, name: String) =
    if (rawName.length == 64 && name.getOrNull(name.length - 9) == '_' && name.takeLast(8).all { it in '0'..'9' || it in 'a'..'f' }) name.dropLast(9) else name

/** A tool's own name as readable words, e.g. "delete_path" as "Delete path"; blank when there is no usable name. */
private fun approvalToolWords(name: String): String =
    buildString {
        var boundary = false
        for (c in name) {
            val lowerOrDigit = c in 'a'..'z' || c in '0'..'9'
            if (boundary && c in 'A'..'Z') append(' ')
            append(if (lowerOrDigit || c in 'A'..'Z') c else ' ')
            boundary = lowerOrDigit
        }
    }.split(' ').filter(String::isNotBlank)
        .mapIndexed { index, word ->
            when (word.lowercase()) {
                "gmail" -> "Gmail"
                "url" -> "URL"
                else -> word.lowercase().let { if (index == 0) it.replaceFirstChar { char -> char.titlecase() } else it }
            }
        }.joinToString(" ")

/** The longest preview of a command, note or message an approval shows; only text beyond it is cut, and the cut says so. */
internal const val APPROVAL_PREVIEW_MAX = 1000

/** The longest a field of an approval (a subject, a list of recipients) shows before it ends with an ellipsis. */
internal const val APPROVAL_FIELD_MAX = 400

private fun String.clipWithEllipsis(limit: Int) = if (length > limit) take(limit - 1) + "…" else this

private const val CALL_REQUEST_CHANGED = "This request changed. Check it again."
private const val CALL_TOOL_CHANGED = "This tool changed. Ask for it again."
private const val CALL_ALLOWANCES_FULL = "Can't save more. Choose Allow once."
private const val CALL_HERMES_BUSY = "Hermes is busy. Wait a moment and try again."

internal fun callToolApprovalErrorMessage(message: String): String {
    val text = message.trim()
    return when {
        listOf("Invalid approval decision", "Approval proposal mismatch", "Request identity conflicts").any { text.contains(it, ignoreCase = true) } -> CALL_REQUEST_CHANGED
        text.contains("Call is closed or unavailable", ignoreCase = true) -> CALL_INVITATION_ENDED
        text.contains("Tool allowance capacity reached", ignoreCase = true) -> CALL_ALLOWANCES_FULL
        text.contains("Tool changed or is no longer configured", ignoreCase = true) -> CALL_TOOL_CHANGED
        listOf("Tool execution capacity reached", "Tool request capacity reached", "Tool lookup still settling").any { text.contains(it, ignoreCase = true) } -> CALL_HERMES_BUSY
        else -> text.take(240)
    }
}

/** The only receipt shape that may open the phone's owner approval dialog. */
internal fun callProposalNeedingOwnerApproval(receipt: JSONObject): JSONObject? {
    if (receipt.optString("status") != "needs_approval" || (receipt.has("approved_by") && !receipt.isNull("approved_by"))) return null
    val proposal = receipt.optJSONObject("proposal") ?: return null
    val id = proposal.optString("id")
    return proposal.takeIf { id.matches(Regex("[A-Za-z0-9_-]{32,80}")) && it.optJSONObject("arguments") != null }
}

/** The event the call UI reads; allow_call travels only when the proposal states it. */
internal fun callToolApprovalEvent(requestId: String, toolName: String, proposal: JSONObject): JSONObject =
    JSONObject().put("type", "tool_approval").put("request_id", requestId).put("proposal_id", proposal.getString("id"))
        .put("tool_name", toolName).put("arguments", JSONObject(proposal.getJSONObject("arguments").toString()))
        .apply { if (proposal.has("allow_call")) put("allow_call", proposal.get("allow_call")) }
        .apply { if (proposal.has("app_label")) put("app_label", proposal.get("app_label")) }

data class CallToolReceipt(
    val requestId: String,
    val toolName: String,
    val status: String,
    val approvedBy: String? = null,
    val hasResult: Boolean = false,
    val phoneInUse: Boolean = false,
    val resultText: String = "",
) {
    // The same receipt follows the call through every window, including a return from the background.
    internal var faded = false
    internal val chipIdentity get() = listOf(requestId, toolName, if (running) "running" else chipTemplate(), phoneInUse)
    internal fun following(previous: CallToolReceipt?) = apply {
        faded = previous?.faded == true && previous.chipIdentity == chipIdentity
    }
    internal val running get() = status == "ready" || status == "running"
    internal val hasChip get() = running || phoneInUse || chipTemplate() != null
    internal val hasEndedChip get() = status != "needs_approval" && chipTemplate() != null

    companion object {
        private val decisions = setOf("chat_yolo", "profile_off", "smart", "memory", "call_allowance", "owner")
        private val statuses = setOf("ready", "running", "needs_approval", "transferred", "completed", "failed", "denied", "expired", "uncertain",
            "cancelled", "unavailable", "not_sent", "submission_unconfirmed")

        fun from(value: JSONObject, saved: Boolean = false): CallToolReceipt? {
            val requestId = value.optString("request_id")
            val toolName = value.optString("tool_name")
            // The phone's own states of a request still waiting (Hermes out of reach, a result not arrived) show it as running: while
            // Hermes can't be reached its chip says so (device round 1: a read asked during an outage had no chip at all).
            val status = value.optString("status").let { if (it in PHONE_LINK_STATES) "running" else it }
            if (!requestId.matches(Regex("[A-Za-z0-9_-]{1,160}")) || toolName.isBlank() || toolName.length > 200 || status !in statuses) return null
            // A hand-over runs in the chat, not as a tool on the call screen (as in 1.2.0); the call timeline still records it.
            if (toolName in setOf("hermes_work", "hermes_follow")) return null
            val approvedBy = if (value.has("approved_by") && !value.isNull("approved_by")) value.optString("approved_by").takeIf(decisions::contains) else null
            // Fixed reads omit private contents; gateway receipts still require their actual result.
            val fixedReadResult = status == "completed" && !value.has("tool_id") && value.opt("result_present") == true &&
                toolName in setOf("discover_tools", "hermes_search", "hermes_memory", "hermes_skills", "hermes_context")
            // Saved timeline receipts carry whether a result arrived; an older saved completed receipt predates the flag and still completed.
            val savedCompleted = saved && status == "completed" && value.opt("result_present") != false
            return CallToolReceipt(requestId, toolName, status, approvedBy, (value.has("result") && !value.isNull("result")) || fixedReadResult || savedCompleted,
                status in setOf("failed", "uncertain") && value.optString("error_code") == "phone_in_use",
                callReceiptResultText(value.opt("result")))
        }
    }
}

internal const val CALL_CANVAS_RESULT_MAX = 280

/** One bounded plain-text line for a tool result card; no raw log or nested payload reaches the canvas unbounded. */
internal fun callReceiptResultText(value: Any?): String {
    val raw = when (value) {
        null, JSONObject.NULL -> ""
        is String -> value
        is JSONObject -> callReceiptObjectText(value)
        is Number, is Boolean -> value.toString()
        else -> ""
    }
    return boundedNotificationText(raw, CALL_CANVAS_RESULT_MAX)
}

private fun callReceiptObjectText(value: JSONObject): String {
    for (key in listOf("summary", "text", "message", "content", "output", "answer", "detail")) {
        val item = value.opt(key)
        if (item is String && item.isNotBlank()) return item
    }
    value.optJSONObject("result")?.let { nested -> callReceiptObjectText(nested).takeIf(String::isNotBlank)?.let { return it } }
    val list = value.optJSONArray("items") ?: value.optJSONArray("notes") ?: value.optJSONArray("results")
    if (list != null) {
        val lines = (0 until minOf(list.length(), 6)).mapNotNull { index ->
            when (val item = list.opt(index)) {
                is JSONObject -> listOf("title", "name", "text", "summary").firstNotNullOfOrNull { key -> item.optString(key).takeIf(String::isNotBlank) }
                is String -> item.takeIf(String::isNotBlank)
                else -> null
            }
        }
        if (lines.isNotEmpty()) return lines.joinDots()
    }
    return ""
}

internal fun CallToolReceipt.chipSubject(localize: (String) -> String = { it }): String {
    val name = CallToolName(toolName)
    return localize(name.action) + if (name.service.isBlank()) "" else " · " + name.service
}

internal fun CallToolReceipt.statusLabel(localize: (String) -> String = { it }): String? =
    if (running) chipSubject(localize) else null

/** The receipt texts that reach uiText whole or as templates, including the chip's ending templates and their fixed subjects. */
internal val CallToolStrings = listOf(
    "Needs approval", "Not confirmed", "Not sent", "Unavailable", "Handed off", "Action denied", "Approval expired", "Action cancelled", "You're using the phone", HERMES_UNREACHABLE_LINE,
    "{0} · Complete", "{0} · Failed", "{0} outcome unclear",
    CALL_REQUEST_CHANGED, CALL_TOOL_CHANGED, CALL_ALLOWANCES_FULL, CALL_HERMES_BUSY,
) + AgentPhoneStepWords.values + toolPlainNames.values

/**
 * The approval a card shows for the account [origin]/[owner]/[profile]: the call's first, only while the call runs in that account. Every
 * host of the card (the app, the watched phone, Take control) asks this one question (R3-F9).
 */
internal fun CallState.pendingApprovalFor(origin: String, owner: String, profile: String): CallToolApproval? =
    toolApprovals.firstOrNull()?.takeIf { active && conversationScope?.let { it.origin == origin && it.owner == owner && it.profile == profile } == true }

internal fun CallState.withToolReceipt(receipt: CallToolReceipt): CallState {
    val previous = toolReceipts.firstOrNull { it.requestId == receipt.requestId }
    if (previous == receipt) return this
    return copy(toolReceipts = (toolReceipts.filterNot { it === previous } + receipt.following(previous)).takeLast(8))
}

/** The tool chip's line: while Hermes can't be reached, a tool still waiting says so instead of spinning. */
internal fun CallToolReceipt.chipText(unreachable: Boolean, localize: (String) -> String = { it }): String? =
    if (unreachable && (running || status == "needs_approval")) localize(HERMES_UNREACHABLE_LINE) else chipLabel(localize)

/** Translate the action and outcome independently, keeping the service name as written. */
internal fun CallToolReceipt.chipLabel(localize: (String) -> String = { it }): String? {
    if (phoneInUse) return localize("You're using the phone")
    statusLabel(localize)?.let { return it }
    val template = chipTemplate() ?: return null
    return if ("{0}" in template) localize(template).replace("{0}", chipSubject(localize)) else localize(template)
}

/** The chip's ending line with its subject left as {0}, so the wording is a catalog key and the subject goes in after. */
internal fun CallToolReceipt.chipTemplate(): String? = when (status) {
    "needs_approval" -> "Needs approval"
    "completed" -> if (hasResult) "{0} · Complete" else "Not confirmed"
    "failed" -> "{0} · Failed"
    "denied" -> "Action denied"
    "expired" -> "Approval expired"
    "cancelled" -> "Action cancelled"
    "uncertain" -> "{0} outcome unclear"
    "transferred" -> "Handed off"
    "unavailable" -> "Unavailable"
    "not_sent" -> "Not sent"
    "submission_unconfirmed" -> "Not confirmed"
    else -> null
}

/** What an ended call's saved receipt says: pending work is left out, and uncertain outcomes stay honest. */
internal fun CallToolReceipt.endedLabel(localize: (String) -> String = { it }): String? =
    if (running || status == "needs_approval") null else if (phoneInUse) copy(phoneInUse = false).chipLabel(localize) else chipLabel(localize)
