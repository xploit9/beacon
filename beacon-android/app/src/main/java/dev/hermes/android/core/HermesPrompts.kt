package dev.hermes.android.core

import dev.hermes.android.ui.historyRowSource
import dev.hermes.android.ui.replyQuoteParts
import dev.hermes.android.ui.splitAttachedMedia
import dev.hermes.android.ui.withoutHermesContextFooter
import org.json.JSONObject

/*
 * Row 510: the commands whose turn Hermes saves as a prompt of its own making. Each is told by the exact text Hermes writes around the
 * owner's words (hermes-agent: agent/plan_prompt.py, agent/learn_prompt.py, hermes_cli/init_command.py, agent/skill_commands.py with
 * session_rules/turns.py, hermes_cli/goals.py, hermes_cli/loops.py, hermes_cli/heartbeat.py, hermes_cli/blueprint_cmd.py). Text that only
 * looks similar stays as it is. /moa saves the bare words, so nothing is there to cut.
 */

/** The quiet lines Hermes' own automatic turns use. The loop's template takes its run number. */
internal const val GOAL_CONTINUED_LABEL = "Goal continued"
internal const val GOAL_CHECKED_LABEL = "Checked the goal"
internal const val LOOP_RUN_LABEL = "Loop · run {0}"
internal const val HEARTBEAT_LABEL = "Heartbeat"
internal val AutomaticTurnStrings = listOf(GOAL_CONTINUED_LABEL, GOAL_CHECKED_LABEL, LOOP_RUN_LABEL, HEARTBEAT_LABEL)

/** [words] are the owner's inside Hermes' prompt, [refs] the phone's @-reference lines after it: shown, and theirs to drop in Edit. */
internal data class HermesPrompt(val command: String, val words: String, val head: String? = null, val tail: String = "", val refs: String = "", val automatic: Boolean = false) {
    /** What the owner sees: "/<command> <their words>". */
    val shown get() = listOf(command, words).filter(String::isNotEmpty).joinToString(" ") + if (refs.isEmpty()) "" else "\n\n$refs"
    /** The same prompt around [other] words; null where Hermes' text has no place for them. */
    fun with(other: String): String? = head?.let { it + other + tail }
}

private val sentRefs = Regex("""(?:\n+@(?:file|image):[^\n]*)+\s*$""")

private const val PLAN_HEAD = "[/plan — plan mode]\n\n"
private const val LEARN_HEAD = "[/learn] The user wants you to learn a reusable skill from the request below, and save it.\n\nTHE REQUEST:\n"
private const val LEARN_NO_WORDS = "the workflow we just went through in this conversation — review the steps taken and distill them into a reusable skill"
private const val INIT_HEAD = "[/init] The user wants you to "
private const val INIT_END = "Flat and scannable — no deep nesting."
private const val INIT_NOTES = "\n\nUSER NOTES — honor these while authoring (they override the defaults above where they conflict):\n"
private const val SKILL_HEAD = "[IMPORTANT: The user has invoked the \""
private const val GOAL_HEAD = "[Continuing toward your standing goal"
private const val GOAL_CHECK_HEAD = "[Checking the blocker on your paused goal"
private const val LOOP_HEAD = "[/loop wakeup #"
private const val HEARTBEAT_HEAD = "[Heartbeat — recurring instruction, fires every "
private const val BLUEPRINT_HEAD = "Set up the '"
/** A schedule's run (hermes-agent: cron/scheduler_prompt.py): how to deliver and the time of the run stand in front of the job's own words. */
private const val CRON_HEAD = "[IMPORTANT: You are running as a scheduled cron job. "
private const val SKILL_WORDS = "\n\nThe user has provided the following instruction alongside the skill invocation: "
private val automaticHeads = listOf(GOAL_HEAD, GOAL_CHECK_HEAD, LOOP_HEAD, HEARTBEAT_HEAD)
private val promptHeads = listOf(PLAN_HEAD, LEARN_HEAD, INIT_HEAD, SKILL_HEAD, GOAL_HEAD, GOAL_CHECK_HEAD, LOOP_HEAD, HEARTBEAT_HEAD, BLUEPRINT_HEAD, CRON_HEAD)
private val blueprintSeed = Regex("""Set up the '[^\n]*' automation for me \(automation blueprint '([^'\n]+)'\)\. """)

/** The prompt [saved] is, when it starts with one of Hermes' own; else null. */
internal fun hermesPrompt(saved: String): HermesPrompt? {
    // A command's files are named after whatever Hermes wrote, and Hermes' footer comes after those: both come off first.
    val footless = withoutHermesContextFooter(saved)
    val at = sentRefs.find(footless)?.range?.first ?: footless.length
    return templatePrompt(footless.substring(0, at))?.copy(refs = footless.substring(at).trim())
}

private fun templatePrompt(text: String): HermesPrompt? {
    fun cut(command: String, from: Int, to: Int) =
        HermesPrompt(command, text.substring(from, to).trim(), text.substring(0, from), text.substring(to))
    fun first(from: Int, vararg ends: String) = ends.map { text.indexOf(it, from) }.filter { it >= 0 }.minOrNull()
    return when {
        text.startsWith(PLAN_HEAD + "For this turn, you are in PLAN MODE") -> {
            val end = text.lastIndexOf("\n\nWrite the plan for an implementer with zero context")
            val task = text.indexOf("\nTask to plan:\n")
            val bare = text.indexOf("\nNo explicit task was given with /plan")
            when {
                task in 0 until end -> cut("/plan", task + "\nTask to plan:\n".length, end)
                bare in 0 until end -> HermesPrompt("/plan", "", text.substring(0, bare + 1) + "Task to plan:\n", text.substring(end))
                else -> null
            }
        }
        text.startsWith(LEARN_HEAD) -> {
            val end = text.lastIndexOf("\n\nThe request is open-ended and may mix")
            if (end < LEARN_HEAD.length) null else HermesPrompt("/learn", text.substring(LEARN_HEAD.length, end).trim().takeUnless { it == LEARN_NO_WORDS }.orEmpty(),
                LEARN_HEAD, text.substring(end))
        }
        text.startsWith(INIT_HEAD) -> {
            val notes = text.lastIndexOf(INIT_END + INIT_NOTES)
            val end = text.lastIndexOf(INIT_END) + INIT_END.length
            when {
                notes >= 0 -> cut("/init", notes + INIT_END.length + INIT_NOTES.length, text.length)
                end >= INIT_END.length -> HermesPrompt("/init", "", text.substring(0, end) + INIT_NOTES)
                else -> null
            }
        }
        text.startsWith(CRON_HEAD) -> cronPrompt(text, 0, "")
        text.startsWith(SKILL_HEAD) -> skillPrompt(text)
        listOf("$GOAL_HEAD]", "$GOAL_HEAD — a quality gate failed]", "$GOAL_CHECK_HEAD]").any { text.startsWith("$it\nGoal: ") } -> {
            val from = text.indexOf("\nGoal: ") + "\nGoal: ".length
            // Hermes 1.1.0 puts a line about interruptions right behind the goal, and checks a paused goal's blocker by itself.
            first(from, "\n\nIf the user interrupts, address their message", "\nThe goal paused waiting on this external condition: ", "\n\nContinue working toward", "\n\nCompletion contract:\n", "\n\nAdditional criteria the user added mid-loop:\n", "\n\nThe quality gate command below")
                ?.let { cut("/goal", from, it).copy(automatic = true) }
        }
        text.startsWith(LOOP_HEAD) -> text.indexOf("]\nRecurring task: ").takeIf { it >= 0 }?.plus("]\nRecurring task: ".length)?.let { from ->
            first(from, "\n\nStop condition: ", "\n\nThis is an automatic wakeup from the /loop")?.let { cut("/loop", from, it).copy(automatic = true) }
        }
        text.startsWith(HEARTBEAT_HEAD) -> {
            val from = text.indexOf("]\n") + 2
            val end = text.lastIndexOf("\n\nIf there is nothing meaningful to do or report")
            if (from < 2 || end < from) null else cut("/heartbeat", from, end).copy(automatic = true)
        }
        text.startsWith(BLUEPRINT_HEAD) && "\n\nAsk me for each of these, one at a time, offering the default in " in text ->
            blueprintSeed.matchAt(text, 0)?.let { HermesPrompt("/blueprint", it.groupValues[1]) }
        else -> null
    }
}

private val loopWakeup = Regex("""^\[/loop wakeup #([^,\]\s]+)""")

/** The quiet event line [prompt] stands for when Hermes generated the turn itself. */
private fun automaticLabel(prompt: HermesPrompt): String? {
    if (!prompt.automatic) return null
    return when (prompt.command) {
        "/goal" -> if (prompt.head?.startsWith(GOAL_CHECK_HEAD) == true) GOAL_CHECKED_LABEL else GOAL_CONTINUED_LABEL
        "/loop" -> loopWakeup.find(prompt.head.orEmpty())?.groupValues?.get(1)?.let { "Loop · run $it" }
        "/heartbeat" -> HEARTBEAT_LABEL
        else -> null
    }
}

/** The quiet event line [content] is when Hermes saved an automatic turn template, else null. */
internal fun automaticPromptLabel(content: String): String? =
    if (automaticHeads.none(content::startsWith)) null else hermesPrompt(content)?.let(::automaticLabel)

/**
 * The quiet event line a saved automatic row stands for: never a row a person submitted. Only the gateway names the kind; a turn of the
 * computer's own app, and an older Hermes' goal, is saved with none (tui_gateway/prompt_turn.py), so the exact template tells it.
 */
internal fun automaticRowLabel(row: JSONObject): String? {
    if (row.string("role") != "user" || row.string("display_kind") !in setOf("", "internal_notification")) return null
    return automaticPromptLabel(messageContentText("user", savedRowContent(row)))?.takeIf { submissionIds(row.opt("display_metadata")).isEmpty() }
}

private val loopRun = Regex("""^Loop · run (.+)$""")

/** An automatic turn's own label in the app's language. Only for a message or a kept line known to be one: a chat may be titled "Heartbeat". */
internal fun automaticTurnText(label: String, translate: (String) -> String = { it }): String =
    loopRun.matchEntire(label)?.let { run -> translate(LOOP_RUN_LABEL).replace("{0}", run.groupValues[1]) }
        ?: translate(label)

/** The job's own words in a schedule's run, from [at] on; [skill] is what it loads first. */
private fun cronPrompt(text: String, at: Int, skill: String): HermesPrompt? {
    val time = text.indexOf("]\n\n[CURRENT RUN TIME: ", at)
    val from = if (time < 0) -1 else text.indexOf("]\n\n", time + 3)
    return if (from < 0) null else HermesPrompt(skill, text.substring(from + 3).trim(), text.substring(0, from + 3))
}

/** A skill, a bundle or stacked skills. The command is the name Hermes itself shows (describe_skill_invocation). */
private fun skillPrompt(text: String): HermesPrompt? {
    val close = text.indexOf('"', SKILL_HEAD.length)
    if (close < 0) return null
    val name = text.substring(SKILL_HEAD.length, close)
    val command = if (name.startsWith("/")) name else "/$name"
    val run = text.lastIndexOf(SKILL_WORDS + CRON_HEAD)
    if (run >= 0) return cronPrompt(text, run + SKILL_WORDS.length, command)
    if (text.startsWith("\" skill, indicating they want you to follow its instructions. The full skill content is loaded below.]", close)) {
        // The skill's own body may quote the marker: the last one is the owner's.
        val at = text.lastIndexOf(SKILL_WORDS)
        if (at < 0) return HermesPrompt(command, "", text + SKILL_WORDS)
        val from = at + SKILL_WORDS.length
        val to = text.indexOf("\n\n[Runtime note:", from).takeIf { it >= 0 } ?: text.length
        return HermesPrompt(command, text.substring(from, to).trim(), text.substring(0, from), text.substring(to))
    }
    if (!text.startsWith("\" skill bundle, loading ", close) && !text.startsWith("\" stacked skill bundle, loading ", close)) return null
    // A bundle puts the instruction in its header, before the first skill.
    val headerEnd = text.indexOf("\n\n[Loaded as part of the ").takeIf { it >= 0 } ?: text.length
    val header = text.substring(0, headerEnd)
    val marker = "\nUser instruction: "
    val at = header.indexOf(marker)
    if (at < 0) return HermesPrompt(command, "", "$header\n$marker", text.substring(headerEnd))
    val from = at + marker.length
    return HermesPrompt(command, header.substring(from).trim(), text.substring(0, from), text.substring(headerEnd))
}

/**
 * The prompt in a saved user row, and what stands in front of it: nothing, a reply quote, or Hermes' own notes about a sent file.
 * Anything the owner wrote in front of it makes the whole row their own words.
 */
private fun promptInRow(content: String): Pair<String, HermesPrompt>? {
    if (promptHeads.none { it in content }) return null
    var at = 0
    while (true) {
        if (promptHeads.any { content.startsWith(it, at) }) {
            val lead = content.substring(0, at)
            if (lead.isEmpty() || replyQuoteParts(lead)?.body?.isEmpty() == true || splitAttachedMedia(lead).text.isBlank())
                hermesPrompt(content.substring(at))?.let { return lead to it }
        }
        val next = content.indexOf("\n\n", at)
        if (next < 0) return null
        at = next + 2
    }
}

/** A saved user row's words with a Hermes prompt read as the command the owner ran. */
internal fun shownUserText(content: String): String = promptInRow(content)?.let { (lead, prompt) -> lead + prompt.shown } ?: content

/**
 * What goes to Hermes when [typed] replaces the saved turn [saved] (Try again, Edit). A turn that reads as a command goes as Hermes' own
 * prompt, unchanged or around the new words, never as the short line. An unchanged Ask Beacon question goes with [status], the state
 * of now, in place of the saved one (row 155). "" sends [typed] itself.
 */
internal fun promptWire(saved: String, typed: String, status: String = ""): String {
    // Hermes writes its @-reference footer anew for the prompt it is sent.
    val clean = withoutHermesContextFooter(saved)
    val row = promptInRow(clean)
    // What the bubble reads; when that is all Hermes was sent, the words go as typed.
    val shown = if (row != null) row.first + row.second.shown else withoutAskStatus(clean)
    if (shown == clean) return ""
    if (typed.trim() == splitAttachedMedia(shown).text.trim()) return if (row != null) clean else withAskStatus(clean, status)
    val prompt = row?.second ?: return ""
    val quote = replyQuoteParts(typed)?.let { typed.substring(0, it.prefixLength) }.orEmpty()
    val line = typed.substring(quote.length).trim()
    if (!line.startsWith(prompt.command) || line.getOrNull(prompt.command.length)?.isWhitespace() == false) return ""
    return prompt.with(line.substring(prompt.command.length).trim())?.let { quote + it }.orEmpty()
}

// Hermes' list preview is the first 60 characters on one line and its stand-in title the first line, cut at 48: neither keeps the owner's words.
private val promptLines = listOf(
    Regex("""\[/plan — plan mode\](?: #\d+| {2}For this turn.*)?""") to "/plan",
    Regex("""\[/learn\] The user wants you to.*""") to "/learn",
    Regex("""\[/init\] The user wants you to.*""") to "/init",
    Regex("""Set up the '.*' automation for me \(automation.*""") to "/blueprint",
)
private val goalLine = Regex("""\[Continuing toward your standing goal.*""")
private val goalCheckLine = Regex("""\[Checking the blocker on your paused goal.*""")
private val loopLine = Regex("""\[/loop wakeup #(\d+).*""")
private val heartbeatLine = Regex("""\[Heartbeat — recurring instruction.*""")
/** Hermes titles a schedule's run with the job's name and the time on the computer's clock, often another zone's: the chat itself has the phone's. */
private val runTitle = Regex("""(.+) · [A-Z][a-z]{2} \d{2} \d{2}:\d{2}""")

/** Hermes' own notices on a turn that did not finish (agent/turn_failure_copy.py), each with the phone's plain words for it. */
private const val EARLIER_REQUEST_INTERRUPTED = "An earlier request here was interrupted and won't run again. Some steps may already have run, so check them before you send it again."
internal val turnNoticeWords = mapOf(
    "This turn did not complete. Some actions may already have run; verify their effects before resending." to
        "This reply didn't finish. Some steps may already have run, so check them before you send it again.",
    "Your request was not processed. Send it again if you still want me to carry it out." to
        "Nothing was done with your message. Send it again if you still need it.",
    "An automated delivery was interrupted and was not run again. Some actions may already have run; verify their effects." to
        "An automatic task was interrupted and won't run again. Some steps may already have run, so check them.",
    "An earlier request in this chat was interrupted before Hermes finished it. It will not be run again. It may have partly run: check what it did before you send it again. The conversation is not paused, so your next message runs normally." to
        EARLIER_REQUEST_INTERRUPTED,
    "Hermes restarted before it finished your last message, so that request was stopped and will not be run again. It may have partly run: check what it did before you send it again. The conversation is not paused, so your next message runs normally." to
        EARLIER_REQUEST_INTERRUPTED,
)
/** [text] in plain words when it is such a notice, whole or cut short in a list; null for anything else. */
internal fun turnNotice(text: String): String? = text.trim().let { said ->
    turnNoticeWords[said] ?: said.trimEnd('.', '…').takeIf { it.length >= 40 }?.let { cut -> turnNoticeWords.entries.firstOrNull { it.key.startsWith(cut) }?.value }
}

private const val LOOP_COMPLETE = "LOOP_COMPLETE"

/** Hold a possible sentinel until the stream proves it has other words on its line. */
internal fun withoutLoopMarker(text: String, streaming: Boolean = false): String {
    val end = text.indexOfLast { !it.isWhitespace() } + 1
    if (end == 0) return text
    var start = end
    // Stop on ordinary prose: even a punctuated marker has only this many non-space characters.
    var letters = 0
    while (start > 0 && text[start - 1] != '\n' && text[start - 1] != '\r') {
        start--
        if (!text[start].isWhitespace() && ++letters > LOOP_COMPLETE.length + 1) return text
    }
    val line = text.substring(start, end).trimStart()
    val word = if (line.last() == '.' || line.last() == '!') line.dropLast(1).trimEnd() else line
    if (word.equals(LOOP_COMPLETE, ignoreCase = true) || streaming && end == text.length && LOOP_COMPLETE.startsWith(line, ignoreCase = true))
        return text.substring(0, start).trimEnd()
    return text
}

/** A title or preview Hermes made from one of these prompts, read as the command or quiet event line. */
internal fun hermesPromptLine(line: String, translate: (String) -> String = { it }): String = promptLine(line, translate)

private fun promptLine(line: String, translate: ((String) -> String)?): String {
    promptLines.firstOrNull { it.first.matches(line) }?.let { return it.second }
    if (translate == null) return line
    turnNotice(line)?.let { return translate(it) }
    val label = when {
        goalLine.matches(line) -> GOAL_CONTINUED_LABEL
        goalCheckLine.matches(line) -> GOAL_CHECKED_LABEL
        heartbeatLine.matches(line) -> HEARTBEAT_LABEL
        else -> loopLine.matchEntire(line)?.let { "Loop · run ${it.groupValues[1]}" } ?: return line
    }
    return automaticTurnText(label, translate)
}

internal fun hermesSessionTitle(title: String, source: String, translate: (String) -> String): String =
    hermesPromptLine(if (source == "cron") runTitle.matchEntire(title)?.groupValues?.get(1) ?: title else title, translate)

/** Preserve generated previews in cached rows until the renderer knows their language. */
internal fun JSONObject.withPromptLines(translate: ((String) -> String)? = null): JSONObject = apply {
    for (field in listOf("title", "preview")) (opt(field) as? String)?.let { line ->
        val shown = if (field == "title") hermesSessionTitle(line, historyRowSource(this), translate ?: { it }) else promptLine(line, translate)
        if (shown != line) put(field, shown)
    }
}
