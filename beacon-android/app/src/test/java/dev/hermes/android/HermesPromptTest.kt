package dev.hermes.android

import dev.hermes.android.core.automaticPromptLabel
import dev.hermes.android.core.automaticRowLabel
import dev.hermes.android.core.automaticTurnText
import dev.hermes.android.core.hermesPromptLine
import dev.hermes.android.core.hermesPrompt
import dev.hermes.android.core.historyRowContent
import dev.hermes.android.core.isOwnMessageRow
import dev.hermes.android.core.isSteeringText
import dev.hermes.android.core.json
import dev.hermes.android.core.messageContentText
import dev.hermes.android.core.promptWire
import dev.hermes.android.core.savedRowContent
import dev.hermes.android.core.shownUserText
import dev.hermes.android.core.string
import dev.hermes.android.core.withPromptLines
import dev.hermes.android.ui.SlashDispatch
import dev.hermes.android.ui.chatPreviewText
import dev.hermes.android.ui.isOwnMessage
import dev.hermes.android.ui.oneTurnMode
import dev.hermes.android.ui.slashDispatch
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Row 510: a turn Hermes saved as its own long prompt reads as the command the owner ran. The texts around the words are Hermes' own. */
class HermesPromptTest {
    @Test fun terminalLoopMarkerIsNotAssistantText() {
        for ((saved, shown) in listOf(
            "pear\r\n  loop_complete ! \n" to "pear",
            "LOOP_COMPLETE" to "",
            "The word LOOP_COMPLETE stays." to "The word LOOP_COMPLETE stays.",
            "LOOP_COMPLETE\nMore words." to "LOOP_COMPLETE\nMore words.",
            "pear\nLOOP_COMPLETE?" to "pear\nLOOP_COMPLETE?",
        )) assertEquals(shown, messageContentText("assistant", saved))
        assertEquals("LOOP_COMPLETE", messageContentText("user", "LOOP_COMPLETE"))
        assertEquals("pear", messageContentText("assistant", JSONArray().put(json("text" to "pear")).put(json("text" to "LOOP_COMPLETE"))))
    }

    @Test fun onlyTheLastLineCanEndALoopEvenBehindALongAnswer() {
        val answer = "A line of words. ".repeat(2_000) + "done"
        fun shown(tail: String) = dev.hermes.android.core.withoutLoopMarker(answer + tail, streaming = true)
        assertEquals(answer, shown("\r\n  looP_complete\t!  \n"))
        assertEquals(answer, shown("\r LO"))
        for (tail in listOf("\nLO ", "\nLOO!", "\nLOOP_COMPLETE?", "\nLOOP_COMPLETE more", "\n.\n", "\n\u2003!")) {
            assertEquals(answer + tail, shown(tail))
        }
    }

    @Test fun aStreamingLoopMarkerStaysOutOfViewUntilItsLineIsOrdinaryText() {
        for (tail in listOf("LO", " LOOP_COM", "LOOP_COMPLETE", "LOOP_COMPLETE . \n"))
            assertEquals("pear", dev.hermes.android.core.withoutLoopMarker("pear\n$tail", streaming = true))
        assertEquals("pear\nLOOP_COMPLETE is an instruction", dev.hermes.android.core.withoutLoopMarker("pear\nLOOP_COMPLETE is an instruction", streaming = true))
        assertEquals("pear\nLO", dev.hermes.android.core.withoutLoopMarker("pear\nLO"))
    }

    private fun plan(task: String) = "[/plan — plan mode]\n\nFor this turn, you are in PLAN MODE — planning only.\n\nSave the plan; say its\npath instead.\n\n" +
        (if (task.isEmpty()) "No explicit task was given with /plan — infer the task from the current conversation context (the thing we have been discussing or working toward). If the conversation does not imply a task, ask a brief clarifying question.\n" else "Task to plan:\n$task\n") +
        "\nWrite the plan for an implementer with zero context for the codebase and\nquestionable taste.\n  but do not start executing in this turn.\n"
    private fun learn(request: String) = "[/learn] The user wants you to learn a reusable skill from the request below, and save it.\n\nTHE REQUEST:\n$request\n\n" +
        "The request is open-ended and may mix two kinds of content.\nlist of reference files it can load on demand."
    private val initPrompt = "[/init] The user wants you to generate an AGENTS.md project-instructions file for the project at: /srv/demo\n\nRules.\n  Flat and scannable — no deep nesting."
    private val skill = "[IMPORTANT: The user has invoked the \"trip-notes\" skill, indicating they want you to follow its instructions. The full skill content is loaded below.]\n\n# Trip notes\nBody."
    private fun instructed(words: String) = "$skill\n\nThe user has provided the following instruction alongside the skill invocation: $words"
    private val bundle = "[IMPORTANT: The user has invoked the \"research\" skill bundle, loading 2 skills together. Treat every skill below as active guidance for this turn.]\n\n" +
        "Skills loaded: a, b\n\nUser instruction: compare the two\n\n[Loaded as part of the \"research\" skill bundle.]\nBody."
    private val goal = "[Continuing toward your standing goal]\nGoal: ship the demo\n\nContinue working toward this goal. Take the next concrete step."
    // Hermes 1.1.0: a line about interruptions behind the goal, and its own check of a paused goal.
    private val priority = "If the user interrupts, address their message before doing more goal work. Answer questions first; never infer permission to resume from a notification."
    private val goal110 = goal.replace("\n\nContinue working", "\n\n$priority\n\nContinue working")
    private val listed110 = goal.replace("\n\nContinue working", "\n\n$priority\n\nGoal checklist (✓ previously reported, ○ outstanding; recheck if contradicted):\n○ film it\n\nContinue working")
    private val blocker110 = "[Checking the blocker on your paused goal]\nGoal: ship the demo\nThe goal paused waiting on this external condition: a sign-in\n\nThis automated check is not a user reply."
    private val loop = "[/loop wakeup #2, every 5m]\nRecurring task: check the build\n\nThis is an automatic wakeup from the /loop the user set. Perform the task."
    private val heartbeat = "[Heartbeat — recurring instruction, fires every 1h]\nwater the plants\n\nIf there is nothing meaningful to do or report for this instruction right now, reply briefly."
    private val blueprint = "Set up the 'Morning brief' automation for me (automation blueprint 'morning-brief'). A daily brief.\n\n" +
        "Ask me for each of these, one at a time, offering the default in brackets if I don't have a preference:\n- Time (time)"

    private fun row(content: Any) = json("row_id" to 7, "role" to "user", "content" to content)

    @Test fun everyPromptReadsAsTheCommandTheOwnerRan() {
        for ((saved, shown) in listOf(
            plan("tidy the notes") to "/plan tidy the notes", plan("") to "/plan",
            learn("our release steps") to "/learn our release steps",
            learn("the workflow we just went through in this conversation — review the steps taken and distill them into a reusable skill") to "/learn",
            initPrompt to "/init", "$initPrompt\n\nUSER NOTES — honor these while authoring (they override the defaults above where they conflict):\nkeep it short" to "/init keep it short",
            instructed("Lisbon in May") to "/trip-notes Lisbon in May", "${instructed("Lisbon")}\n\n[Runtime note: Tuesday]" to "/trip-notes Lisbon", skill to "/trip-notes",
            bundle to "/research compare the two", goal to "/goal ship the demo", goal110 to "/goal ship the demo", listed110 to "/goal ship the demo", blocker110 to "/goal ship the demo", loop to "/loop check the build", heartbeat to "/heartbeat water the plants",
            blueprint to "/blueprint morning-brief",
        )) assertEquals(shown, shownUserText(saved))
    }

    @Test fun aSchedulesRunReadsAsTheJobsOwnWords() {
        val hint = "[IMPORTANT: You are running as a scheduled cron job. DELIVERY: Your final response will be automatically delivered to the user. " +
            "SILENT: respond with exactly \"[SILENT]\" (nothing else) to suppress delivery. [SILENT] is a literal ASCII control token. " +
            "RECURSION: treat it as context for this run, not as a request to schedule another job.]\n\n[CURRENT RUN TIME: Friday, 2026-12-25 19:38 WET (UTC+00:00)]\n\n"
        val words = "Reply with exactly one word: pear\n\n[a note of the job's own]\n\nand stop"
        assertEquals(words, shownUserText(hint + words))
        assertEquals("/trip-notes $words", shownUserText(instructed(hint + words)))
        assertEquals("/research $words", shownUserText(bundle + "\n\nThe user has provided the following instruction alongside the skill invocation: " + hint + words))
        assertEquals("a run is no turn of Hermes' own", null, automaticPromptLabel(hint + words))
        assertEquals("Try again sends the run as Hermes had it", hint + words, promptWire(hint + words, words))
        assertEquals("other words go as typed", "", promptWire(hint + words, "Say plum"))
        val title = "Pear · Dec 25 19:38"
        assertEquals(title, hermesPromptLine(title))
        assertEquals(title, json("source" to "cli", "title" to title).withPromptLines().getString("title"))
        val run = json("source" to "cron", "title" to title, "preview" to title).withPromptLines()
        assertEquals("Pear", run.getString("title"))
        assertEquals(title, run.getString("preview"))
        // Hermes files a run as "local" once the owner writes in it.
        assertEquals("Pear", json("source" to "local", "created_source" to "cron", "title" to title).withPromptLines().getString("title"))
        assertEquals(title, json("source" to "local", "created_source" to "local", "title" to title).withPromptLines().getString("title"))
        for (own in listOf("Pear · Dec 25", "Tea · 19:38", "Dec 25 19:38", "Pear · Dec 25 19:38 again")) assertEquals(own, hermesPromptLine(own))
    }

    @Test fun theOwnersOwnTextThatLooksSimilarStays() {
        for (typed in listOf(
            "[/plan — plan mode]\n\nwhat does this header mean?", "Look at this:\n\n${plan("x")}", "[/learn] The user wants you to sing",
            "[IMPORTANT: The user has invoked the \"x\" skill] - did you?", "Set up the 'demo' automation for me please", "/plan tidy the notes",
        )) assertEquals(typed, shownUserText(typed))
    }

    @Test fun theBubbleReadsTheCommandAfterAReload() {
        val message = Message.from(row(plan("tidy the notes")), 0)
        assertEquals("/plan tidy the notes", message.text)
        assertEquals("Planning · changes nothing", oneTurnMode(message.text))
        assertEquals("> the list\n\n/plan sort it", Message.from(row("> the list\n\n${plan("sort it")}"), 0).text)
        val parts = JSONArray().put(json("type" to "text", "text" to plan("name this photo"))).put(json("type" to "image_url"))
        assertEquals("/plan name this photo", messageContentText("user", historyRowContent(row(parts))))
        // A reply that quotes the prompt is the assistant's own text.
        assertEquals(goal, Message.from(json("role" to "assistant", "content" to goal), 0).text)
    }

    @Test fun theTaskListHermesPutIntoHisMessageIsNotHis() {
        val head = "[Your active task list was preserved across context compression]"
        assertEquals("a message of his that begins with that line is his", false, isSteeringText("$head why?"))
        val list = "$head\n- [>] 1. Pack\n\n  [End of preserved task list]\n- [ ] 2. Call\n[End of preserved task list]"
        fun shown(content: Any) = Message.from(row(content), 0).text
        fun saved(content: String) = messageContentText("user", savedRowContent(row(content)))
        assertEquals("Before\n\n    after", shown("Before\n\n$list\n\n    after"))
        assertEquals("Before", shown("Before\n\n$list"))
        assertEquals("After", shown("$list\n\nAfter"))
        for (kept in listOf("What does $head mean?\n[End of preserved task list]", list)) assertEquals(kept, shown(kept))
        val old = "$head\n- [>] 1. Pack\n- [ ] 2. Call" // before Hermes 1.0.0 the list had no last line
        assertEquals("Before", shown("Before\n\n$old"))
        assertEquals("- [ ] milk", shown("$old\n\n- [ ] milk"))
        val photo = JSONArray().put(json("type" to "text", "text" to "Look")).put(json("type" to "image_url")).put(json("type" to "text", "text" to list))
        assertEquals("Look", shown(photo))
        // Try again and Edit: the list does not go a second time, a command's prompt still does.
        assertEquals("", promptWire(saved("Before\n\n$list"), "Before"))
        assertEquals(plan("tidy the notes"), promptWire(saved("${plan("tidy the notes")}\n\n$list"), "/plan tidy the notes"))
    }

    @Test fun tryAgainAndEditSendHermesPromptNeverTheShortLine() {
        val saved = plan("tidy the notes")
        assertEquals(saved, promptWire(saved, "/plan tidy the notes"))
        assertEquals(plan("tidy the desk"), promptWire(saved, "/plan tidy the desk"))
        assertEquals("> the list\n\n${plan("sort it")}", promptWire("> the list\n\n$saved", "> the list\n\n/plan sort it"))
        assertEquals("edited into plain words", "", promptWire(saved, "Tidy the notes"))
        assertEquals("another command", "", promptWire(saved, "/planner x"))
        assertEquals("an ordinary turn", "", promptWire("tidy the notes", "tidy the notes"))
        assertEquals(instructed("Porto"), promptWire(instructed("Lisbon"), "/trip-notes Porto"))
        // A file's reference goes once, and stays dropped when the owner drops it.
        val file = "$saved\n\n${'@'}file:notes.txt"
        assertEquals("/plan tidy the notes\n\n${'@'}file:notes.txt", shownUserText(file))
        assertEquals(file, promptWire(file, "/plan tidy the notes\n\n${'@'}file:notes.txt"))
        assertEquals(file, promptWire("$file\n\n--- Attached Context ---\n\nthe file's words", "/plan tidy the notes\n\n${'@'}file:notes.txt"))
        assertEquals(plan("tidy the desk\n\n${'@'}file:notes.txt").trimEnd(), promptWire(file, "/plan tidy the desk\n\n${'@'}file:notes.txt").trimEnd())
        assertEquals(plan("tidy the desk").trimEnd(), promptWire(file, "/plan tidy the desk").trimEnd())
        // The files of a skill with no words, or of a bundle, stand after all of the skill's own text.
        assertEquals("/trip-notes\n\n${'@'}file:notes.txt", shownUserText("$skill\n${'@'}file:notes.txt"))
        assertEquals("/research compare the two\n\n${'@'}file:notes.txt", shownUserText("$bundle\n${'@'}file:notes.txt"))
    }

    @Test fun titlesPreviewsAndAPrefillReadTheCommandToo() {
        for ((line, shown) in listOf(
            "[/plan — plan mode]" to "/plan", "[/plan — plan mode] #2" to "/plan", "[/plan — plan mode]  For this turn, you are in PLAN MODE — pl..." to "/plan",
            "[/learn] The user wants you to learn a reusable sk…" to "/learn", "[Continuing toward your standing goal]" to "Goal continued",
            "[Checking the blocker on your paused goal]" to "Checked the goal", "[/loop wakeup #2, every 5m]" to "Loop · run 2",
            "[Heartbeat — recurring instruction, fires every 1h] water th..." to "Heartbeat", "Tidy the notes" to "Tidy the notes",
        )) assertEquals(shown, hermesPromptLine(line))
        val session = json("title" to "[/init] The user wants you to generate an AGENTS.…", "preview" to "[Heartbeat — recurring instruction, fires every 1h] water th...").withPromptLines()
        assertEquals("/init", session.string("title"))
        assertEquals("Heartbeat", chatPreviewText(session.string("preview")))
        assertEquals("/plan", chatPreviewText("[/plan — plan mode]  For this turn, you are in PLAN MODE — pl..."))
        assertEquals(SlashDispatch.Fill("/plan tidy the notes"), slashDispatch(json("type" to "prefill", "message" to plan("tidy the notes")), "/undo"))
    }

    private val qualityGate = goal.replace("[Continuing toward your standing goal]", "[Continuing toward your standing goal — a quality gate failed]")
        .replace("\n\nContinue working", "\n\nThe quality gate command below must pass before this goal can be declared done.\n\nContinue working")

    private fun automaticRow(content: String, id: Long = 81) = json("row_id" to id, "role" to "user", "display_kind" to "internal_notification",
        "content" to content, "timestamp" to 1_720_000_000.0,
        "display_metadata" to json("presentation" to "user", "gateway_input_owner" to "owner:synthetic"))

    @Test fun automaticPromptsAreToldByTheirExactTemplateAndQuietLabel() {
        for ((saved, label) in listOf(
            goal to "Goal continued", goal110 to "Goal continued", listed110 to "Goal continued", qualityGate to "Goal continued",
            blocker110 to "Checked the goal", loop to "Loop · run 2", heartbeat to "Heartbeat",
        )) {
            val prompt = hermesPrompt(saved)
            assertTrue(saved, prompt?.automatic == true)
            assertEquals(label, automaticPromptLabel(saved))
        }
        // A person's own text that only starts alike stays their own.
        for (typed in listOf(
            "[Continuing toward your standing goal] write me a poem",
            "[Continuing toward your standing goal]\nGoal: x\n\nmy own ending",
            "[/loop wakeup #2, every 5m]\nRecurring task: check the build\n\nmy own words",
            "[Heartbeat — recurring instruction, fires every 1h]\nwater the plants\n\nnot the template ending",
        )) {
            assertNull(automaticPromptLabel(typed))
            assertFalse(typed, hermesPrompt(typed)?.automatic == true)
            assertEquals(typed, shownUserText(typed))
        }
    }

    @Test fun savedAutomaticRowsReadAsQuietLinesAndSubmittedRowsStayHuman() {
        for ((saved, label) in listOf(goal to "Goal continued", blocker110 to "Checked the goal", loop to "Loop · run 2", heartbeat to "Heartbeat")) {
            val row = automaticRow(saved)
            assertEquals(label, automaticRowLabel(row))
            val message = Message.from(row, 0, "s")
            assertEquals("assistant", message.role)
            assertEquals(label, message.text)
            assertTrue(label, message.automatic)
            assertTrue(label, message.isNoteCompletion)
            assertNull(message.completion)
            assertEquals(emptyList<String>(), message.submissions)
            assertTrue(message.media.isEmpty())
            assertFalse(isOwnMessage(message))
            assertFalse(isOwnMessageRow(row))
        }
        // An older Hermes' goal and every turn of the computer's own app carry no kind (audit 64): the exact template and the missing submission id tell them.
        for (metadata in listOf(json("gateway_input_owner" to "owner:synthetic"), json("presentation" to "user"), null)) {
            val older = automaticRow(goal).apply { remove("display_kind"); put("display_metadata", metadata ?: org.json.JSONObject.NULL) }
            assertEquals("Goal continued", automaticRowLabel(older))
            assertTrue(Message.from(older, 0, "s").automatic)
        }
        assertNull("a row Hermes hides stays hidden", automaticRowLabel(automaticRow(goal).put("display_kind", "hidden")))
        // A row a person submitted carries a submission id, even when Hermes saved the prompt itself: it stays the owner's bubble.
        val submittedGoal = json("row_id" to 90, "role" to "user", "content" to goal, "timestamp" to 1_720_000_000.0,
            "display_metadata" to json("submission_id" to "submission-1", "presentation" to "user"))
        assertNull(automaticRowLabel(submittedGoal))
        val human = Message.from(submittedGoal, 0, "s")
        assertEquals("user", human.role)
        assertEquals("/goal ship the demo", human.text)
        assertFalse(human.automatic)
        assertTrue(isOwnMessage(human))
        assertTrue(isOwnMessageRow(submittedGoal))
        // A person's own words in an internal_notification row are never an automatic turn.
        val own = automaticRow("[/loop wakeup #2, every 5m]\nmy own words")
        assertNull(automaticRowLabel(own))
        val ownMessage = Message.from(own, 0, "s")
        assertEquals("user", ownMessage.role)
        assertFalse(ownMessage.automatic)
        assertEquals("[/loop wakeup #2, every 5m]\nmy own words", ownMessage.text)
    }

    @Test fun quietLinesAreTranslatedAndFirstHumanLoopStillEdits() {
        val translate: (String) -> String = { key -> when (key) {
            "Goal continued" -> "Ziel fortgesetzt"; "Checked the goal" -> "Ziel geprüft"
            "Loop · run {0}" -> "Schleife · Durchlauf {0}"; "Heartbeat" -> "Herzschlag"; else -> key
        } }
        assertEquals("Ziel fortgesetzt", hermesPromptLine("[Continuing toward your standing goal]", translate))
        assertEquals("Ziel geprüft", hermesPromptLine("[Checking the blocker on your paused goal]", translate))
        assertEquals("Schleife · Durchlauf 3", hermesPromptLine("[/loop wakeup #3, every 5m]", translate))
        assertEquals("Herzschlag", hermesPromptLine("[Heartbeat — recurring instruction, fires every 1h] water th...", translate))
        assertEquals("Schleife · Durchlauf 3", automaticTurnText("Loop · run 3", translate))
        for (title in listOf("Heartbeat", "Goal continued", "Loop · run 3")) assertEquals("a chat's own title is no line of Hermes'", title, hermesPromptLine(title, translate))
        val session = json("title" to "[Continuing toward your standing goal]", "preview" to "[/loop wakeup #3, every 5m]").withPromptLines(translate)
        assertEquals("Ziel fortgesetzt", session.string("title"))
        assertEquals("Schleife · Durchlauf 3", session.string("preview"))
        // The first human /loop and /goal rows still edit through the full Hermes prompt.
        assertEquals("/loop check the build", shownUserText(loop))
        assertEquals(loop, promptWire(loop, "/loop check the build"))
        assertEquals(loop.replace("check the build", "check the tests"), promptWire(loop, "/loop check the tests"))
        assertEquals(goal, promptWire(goal, "/goal ship the demo"))
        assertEquals(goal.replace("ship the demo", "ship it"), promptWire(goal, "/goal ship it"))
    }
}
