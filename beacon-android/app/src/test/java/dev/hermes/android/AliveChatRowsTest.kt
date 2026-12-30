package dev.hermes.android

import dev.hermes.android.core.LiveAssistantBoundary
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.WaitingChange
import dev.hermes.android.data.pendingDecision
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.UNTIMED
import dev.hermes.android.ui.BeaconPresence
import dev.hermes.android.ui.approvalKindKey
import dev.hermes.android.ui.chatPresenceOf
import dev.hermes.android.ui.liveToolRunning
import dev.hermes.android.ui.argumentsValue
import dev.hermes.android.ui.rawToolName
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/** 336/437, 344, 337, 343, 347, 348, 349, 350 and 333: the alive-chat rows' own data, without a device. */
class AliveChatRowsTest {
    @Test fun inventoryReadsOncePerSecondSettlesAndStopsWhenUnsupported() = runBlocking {
        val snapshots = mutableListOf<Map<String, String>>()
        val waits = mutableListOf<Long>()
        var reads = 0
        watchWorkingChatProfile(read = {
            reads++
            when (reads) {
                1 -> json("sessions" to JSONArray().put(json("id" to "chat", "status" to "working")))
                2 -> json("sessions" to JSONArray())
                else -> throw ApiFailure(-32601, "method not found")
            }
        }, publish = { snapshots += it }, now = { 100L }, sleep = { waits += it })
        assertEquals(listOf(mapOf("chat" to "working"), emptyMap<String, String>()), snapshots)
        assertEquals(listOf(1_000L, 1_000L), waits)
        assertEquals(3, reads)
        var cancelledReads = 0
        try {
            watchWorkingChatProfile(read = { cancelledReads++; json("sessions" to JSONArray()) }, publish = {}, now = { 0L }, sleep = { throw CancellationException() })
        } catch (_: CancellationException) { }
        assertEquals(1, cancelledReads)
    }
    @Test fun liveInventoryKeepsOnlyWorkingStatesAndSettlesImmediately() {
        val rows = JSONArray().put(json("id" to "runtime-one", "session_key" to "one", "status" to "working"))
            .put(json("id" to "two", "status" to "waiting"))
            .put(json("id" to "three", "status" to "starting"))
            .put(json("id" to "idle", "status" to "idle"))
        assertEquals(mapOf("one" to "working", "two" to "waiting", "three" to "starting"), workingChatsOf(rows))
        assertTrue(workingChatsOf(JSONArray().put(json("id" to "one", "status" to "idle"))).isEmpty())
    }
    @Test fun onePresenceSaysWhatTheAssistantDoes() {
        assertEquals(BeaconPresence.NeedsYou, chatPresenceOf(ChatState(streamId = "s", approval = json("kind" to "folder")), onCall = false))
        assertEquals(BeaconPresence.NeedsYou, chatPresenceOf(ChatState(streamId = "s", clarification = json("question" to "Which?")), onCall = false))
        assertEquals(BeaconPresence.Tool, chatPresenceOf(ChatState(streamId = "s", liveTools = listOf(json("name" to "terminal"))), onCall = false))
        assertEquals(BeaconPresence.Writing, chatPresenceOf(ChatState(streamId = "s", liveText = "Words", liveTools = listOf(json("name" to "terminal", "result" to "ok"))), onCall = false))
        assertEquals(BeaconPresence.Thinking, chatPresenceOf(ChatState(streamId = "s"), onCall = false))
        assertEquals(BeaconPresence.OnCall, chatPresenceOf(ChatState(streamId = "s"), onCall = true))
        assertEquals(BeaconPresence.Offline, chatPresenceOf(ChatState(), onCall = false, connected = false))
        assertEquals(BeaconPresence.Idle, chatPresenceOf(ChatState(), onCall = false))
        assertTrue(liveToolRunning(json("name" to "terminal")))
        assertFalse(liveToolRunning(json("name" to "terminal", "result" to "ok")))
        assertFalse(liveToolRunning(json("name" to "terminal", "status" to "completed")))
    }

    @Test fun reasoningIsMeasuredOnceAndFiledOnItsReply() {
        val chat = ChatState(messages = listOf(Message("a1", "assistant", "reply", recordedAt = 2_000)), reasoningStartedAt = 10_000, reasoningEndedAt = 22_000)
        val measured = chat.withMeasuredReasoning()
        assertEquals(12, measured.reasoningSeconds("a1"))
        val beforeReply = chat.copy(messages = listOf(Message("old", "assistant", "Old answer"), Message("prompt", "user", "New question")))
        assertFalse(beforeReply.withMeasuredReasoning().raw.has(REASONING_SECONDS))
        assertFalse("an end nobody saw has no time", chat.copy(reasoningEndedAt = 0).withMeasuredReasoning().raw.has(REASONING_SECONDS))
        assertEquals("Thought for 12 s", reasoningWords(12) { it })
        assertEquals("Thought briefly", reasoningWords(0) { it })
        assertEquals("Thought", reasoningWords(null) { it })
        assertEquals("T:Thought for 12 s", reasoningWords(12) { "T:$it" })
        // History with no phone timing stays plainly "Thought".
        assertFalse(chat.copy(reasoningStartedAt = 0, reasoningEndedAt = 0).withMeasuredReasoning().raw.has(REASONING_SECONDS))
    }

    private val step = json("row_id" to 2, "role" to "assistant", "text" to "", "tool_calls" to JSONArray(listOf(json("id" to "tool-1"))))
    private val savedStep = listOf(json("row_id" to 1, "role" to "user", "text" to "question"), step, json("row_id" to 3, "role" to "tool", "tool_call_id" to "tool-1", "text" to "ok"))
    private val savedAnswer = json("row_id" to 4, "role" to "assistant", "text" to "The answer.", "reasoning" to "second thought")

    /** A turn as this phone hears it: each event at its second. */
    private class Heard(start: ChatState = ChatState(sessionId = "chat-a", streamId = "runtime-a"), private var boundary: LiveAssistantBoundary = LiveAssistantBoundary()) {
        var chat = start
        fun at(second: Int, type: String, payload: JSONObject): Heard = apply {
            val next = boundary.after(type, payload)
            chat = requireNotNull(liveAfterEvent(chat, type, payload, boundary.closed, next) { second * 1_000L }); boundary = next
        }
        /** Hermes' saved rows; [restarted]: Hermes itself came back, so they end the turn. [gap]: they stand for frames it cannot send again, and name the running turn as Hermes does. */
        fun saved(rows: List<JSONObject>, restarted: Boolean = false, gap: Boolean = false) = at(90, "state_saved",
            json("session" to json("session_id" to "chat-a", "messages" to JSONArray(rows)).apply { if (gap) put("active_stream_id", "runtime-a") }, "replay_reset" to restarted).apply { if (gap) put(UNTIMED, true) })
        /** What the final answer says once the turn is let go. */
        fun seconds(): Int? = releaseTerminalChat(chat, "runtime-a", replyConfirmed = true, terminalStatus = "", completedAt = 95_000).reasoningSeconds("4")
    }

    /** Row 344: the saved rows end a turn he left at a tool. The thought before the tool is the step's, never the answer's. */
    @Test fun aStepsThinkingTimeNeverStandsOnTheAnswer() {
        val left = Heard().at(10, "reasoning", json("text" to "first thought")).at(12, "tool", json("id" to "tool-1", "name" to "terminal"))
        left.saved(savedStep + savedAnswer)
        assertEquals("the saved rows ended it", "", left.chat.streamId)
        assertNull(left.seconds())
        assertNull("nor on the step's own row", left.chat.reasoningSeconds("2"))
        // Left at the words before the tool: the tool, the answer's own thought and the answer were missed.
        val words = { Heard().at(10, "reasoning", json("text" to "first thought")).at(12, "token", json("text" to "Let me check.")) }
        assertNull("the saved rows end it", words().saved(savedStep + savedAnswer, restarted = true).seconds())
        val rows = (savedStep + savedAnswer).mapIndexed { i, row -> Message.from(row, i, "chat-a") }
        assertNull("the release ends it", words().apply { chat = chat.copy(messages = rows) }.seconds())
    }

    /** Row 344: a thought this phone did not hear from its first word to its last has no time, never a short one. */
    @Test fun aThoughtHeardOnlyInPartHasNoTime() {
        fun missed(text: String) = json("text" to text, UNTIMED to true)
        fun said(name: String, heard: Heard) = name to heard.apply { chat = chat.copy(messages = listOf(Message("1", "user", "question"), Message("4", "assistant", "The answer."))) }.seconds()
        fun answer(second: Int, heard: Heard) = heard.at(second, "token", json("text" to "The answer."))
        val restored = restoredLive(ChatState(sessionId = "chat-a"), json("reasoning" to "first words"), "runtime-a")
        assertEquals(listOf("watched whole" to 30, "left and back in the middle" to null, "all of it missed" to null, "its end missed" to null, "opened again during it" to null,
            "a whole one after the response" to null, "a missed one, then one watched" to 5, "back after a long gap, in the middle" to null, "left at a tool, back after a long gap in the next one" to null, "thought seen, long gap, answer" to null, "after a long gap a step, then one watched" to 5), listOf(
            said("watched whole", answer(40, Heard().at(10, "reasoning", json("text" to "a ")).at(30, "reasoning", json("text" to "b")))),
            said("left and back in the middle", answer(40, Heard().at(30, "reasoning", missed("a ")).at(35, "reasoning", json("text" to "b")))),
            said("all of it missed", Heard().at(30, "reasoning", missed("a ")).at(30, "token", missed("The ")).at(31, "token", json("text" to "answer."))),
            said("its end missed", Heard().at(10, "reasoning", json("text" to "a ")).at(900, "token", missed("The answer.")).at(901, "done", json("text" to "The answer."))),
            said("opened again during it", answer(40, Heard(restored).at(35, "reasoning", json("text" to " and more")))),
            said("a whole one after the response", answer(40, Heard().at(40, "reasoning", missed("a whole thought")))),
            said("a missed one, then one watched", answer(40, Heard().at(30, "reasoning", missed("a")).at(30, "tool", json("id" to "tool-1", "name" to "terminal")).at(35, "reasoning", json("text" to "b")))),
            said("back after a long gap, in the middle", answer(140, Heard().at(10, "reasoning", json("text" to "a ")).saved(savedStep, gap = true).at(131, "reasoning", json("text" to "c")))),
            said("left at a tool, back after a long gap in the next one", answer(140, Heard().at(10, "reasoning", json("text" to "a ")).at(12, "tool", json("id" to "tool-1", "name" to "terminal"))
                .saved(savedStep, gap = true).at(131, "reasoning", json("text" to "c")))),
            said("thought seen, long gap, answer", Heard().at(10, "reasoning", json("text" to "a")).at(12, "token", json("text" to "The ")).saved(savedStep, gap = true)
                .at(140, "token", json("text" to "answer.")).at(141, "done", json("text" to "The answer."))),
            said("after a long gap a step, then one watched", answer(140, Heard().saved(savedStep.take(1), gap = true).at(130, "tool", json("id" to "tool-1", "name" to "terminal")).at(135, "reasoning", json("text" to "b")))),
        ))
    }

    /** The same turn heard to its last words: the answer's own thought stands on it, also when Hermes' saved rows end the turn. */
    @Test fun aTurnThatItsSavedRowsEndKeepsItsThinkingTime() {
        val heard = Heard().at(10, "reasoning", json("text" to "first thought")).at(12, "tool", json("id" to "tool-1", "name" to "terminal"))
            .at(20, "reasoning", json("text" to "second ")).at(45, "reasoning", json("text" to "thought")).at(60, "token", json("text" to "The answer."))
        heard.saved(savedStep)
        assertEquals("the turn still runs", "runtime-a", heard.chat.streamId)
        assertFalse(heard.chat.raw.has(REASONING_SECONDS))
        heard.saved(savedStep + savedAnswer, restarted = true)
        assertEquals("the saved rows ended it", "", heard.chat.streamId)
        assertEquals(40, heard.seconds())
        assertEquals("the next reply is timed from its own start", 0L to 0L, heard.chat.reasoningStartedAt to heard.chat.reasoningEndedAt)
    }

    @Test fun finishedWorkIsACardWithItsReportNotAReply() {
        val row = json(
            "role" to "user", "display_kind" to "process_complete",
            "display_metadata" to json("display_text" to "Background Process Failed (exit 1): scan the inbox"),
            "content" to JSONArray().put(json("type" to "text", "text" to "line one\nline two")),
        )
        val message = Message.from(row, 0)
        val completion = message.completion
        assertNotNull(completion)
        assertEquals("process", completion!!.kind)
        assertEquals(CompletionStatus.Failed, completion.status)
        assertEquals("Background Process Failed (exit 1): scan the inbox", completion.title)
        assertEquals("line one\nline two", completion.report)
        assertEquals("Background Process Failed (exit 1): scan the inbox", message.text)
        assertNull(completionResult(json("role" to "assistant", "content" to "hello")))
    }

    @Test fun approvalsNameOnlyHermesFolderAndSiteKinds() {
        assertEquals("Open a folder", approvalKindKey(json("kind" to "access", "path" to "/home/owner/notes", "access" to "write")))
        assertEquals("Visit a site", approvalKindKey(json("kind" to "network", "host" to "example.test")))
        assertNull(approvalKindKey(json("kind" to "command", "command" to "npm test")))
        assertNull(approvalKindKey(json("kind" to "folder", "path" to "/home/owner/notes")))
        assertNull(approvalKindKey(json("kind" to "payment")))
    }

    @Test fun pluginCardsKeepTheirDirectiveAndPlugin() {
        val note = eventNote("plugin_card", json("message" to "Open the receipt", "card_id" to "card-1", "plugin_id" to "expenses",
            "directive" to json("name" to "link", "attrs" to json("url" to "https://example.test/r/1"))), 10)
        assertNotNull(note)
        val info = pluginCardInfo(note!!)
        assertEquals("expenses", info!!.pluginId)
        assertEquals("link", info.directive)
        assertEquals("https://example.test/r/1", info.attrs.string("url"))
        // An unknown directive still keeps its plugin id for the generic card.
        val generic = eventNote("plugin_card", json("message" to "Unknown", "card_id" to "card-2", "plugin_id" to "weather"), 20)!!
        assertEquals("weather", pluginCardInfo(generic)!!.pluginId)
        assertEquals("", pluginCardInfo(generic)!!.directive)
    }

    @Test fun outcomesNameTheirTools() {
        val tools = listOf(
            json("name" to "cronjob", "args" to json("action" to "create", "schedule" to "8:00")),
            json("name" to "send_message", "args" to json("platform" to "telegram", "text" to "hi")),
            json("name" to "write_file", "args" to json("path" to "a.txt")),
            json("name" to "write_file", "args" to json("path" to "b.txt")),
        )
        val outcomes = replyOutcomes(tools)
        assertEquals(3, outcomes.size)
        assertEquals(ReplyOutcome.Schedule("08:00"), outcomes[0])
        assertEquals(ReplyOutcome.Sent("Telegram"), outcomes[1])
        assertEquals(ReplyOutcome.Files(2, listOf("a.txt", "b.txt")), outcomes[2])
        // The same two files written again are still two files.
        assertEquals(ReplyOutcome.Files(2, listOf("a.txt", "b.txt")), replyOutcomes(tools + tools)[2])
        assertEquals(listOf(ReplyOutcome.Schedule("08:00")), replyOutcomes(listOf(json("name" to "cronjob_manage", "args" to json("action" to "create", "schedule" to "8:00")))))
    }

    /** The answers are in the shape of Hermes' cronjob_manage and file tools (tools/cronjob_tools.py, tools/file_tools.py). */
    @Test fun outcomesKeepWhatTheirChipOpens() {
        val outcomes = replyOutcomes(listOf(
            json("name" to "cronjob_manage", "args" to json("action" to "create", "schedule" to "8:00")),
            json("name" to "send_message", "args" to json("target" to "telegram:-100200", "message" to "hi")),
            json("name" to "patch", "args" to json("mode" to "patch", "patch" to "*** Begin Patch")),
        ), listOf(
            json("success" to true, "job_id" to "job-7", "name" to "Brief").toString(),
            json("success" to true).toString(),
            json("success" to true, "files_modified" to JSONArray(listOf("/work/a.kt", "/work/b.kt"))).toString(),
        ))
        assertEquals(listOf(ReplyOutcome.Schedule("08:00", "job-7"), ReplyOutcome.Sent("Telegram"), ReplyOutcome.Files(2, listOf("/work/a.kt", "/work/b.kt"))), outcomes)
        // A changed schedule is named by the call when the answer cannot be read.
        assertEquals(listOf(ReplyOutcome.Schedule("9 * * * *", "job-7")),
            replyOutcomes(listOf(json("name" to "cronjob_manage", "args" to json("action" to "update", "job_id" to "job-7", "schedule" to "9 * * * *"))), listOf("cut off")))
    }

    /** As saved by Hermes 1.1.0 (live, 26 Dec): asking which schedules there are showed "Scheduled job". */
    @Test fun aWrappedCallReadsObjectAndSerializedEnvelopesWithoutUnpackingABatch() {
        val first = json("name" to "web_search", "arguments" to json("query" to "fixture"))
        val second = json("name" to "terminal", "arguments" to json("command" to "pwd"))
        for (envelope in listOf(first, first.toString(), JSONArray().put(first).toString())) {
            val tool = json("name" to "tool_call", "args" to json("calls" to envelope))
            assertEquals("web_search", tool.rawToolName())
            assertEquals("fixture", (tool.argumentsValue() as JSONObject).getString("query"))
        }
        val batch = json("calls" to JSONArray().put(first).put(second))
        val tool = json("name" to "tool_call", "args" to batch)
        assertEquals("web_search", tool.rawToolName())
        assertEquals(batch, tool.argumentsValue())
        val mixed = json("calls" to JSONArray().put(first).put(json("name" to "invalid name", "args" to "kept")))
        val mixedTool = json("name" to "tool_call", "args" to mixed)
        assertEquals("Web search and 1 more", dev.hermes.android.ui.toolCardName(mixedTool))
        assertEquals("Web search and 1 more", dev.hermes.android.ui.toolStatusLine(mixedTool))
        assertEquals(mixed, mixedTool.argumentsValue())
    }

    @Test fun aWrappedCallIsReadByWhatItRan() {
        fun wrapped(args: JSONObject) = json("function" to json("name" to "tool_call",
            "arguments" to json("calls" to JSONArray(listOf(json("name" to "cronjob_manage", "arguments" to args)))).toString()))
        assertEquals(emptyList<ReplyOutcome>(), replyOutcomes(listOf(wrapped(json("action" to "list")))))
        assertEquals(listOf(ReplyOutcome.Schedule("08:00", "job-7")),
            replyOutcomes(listOf(wrapped(json("action" to "create", "schedule" to "8:00"))), listOf(json("job_id" to "job-7").toString())))
        assertEquals(listOf(ReplyOutcome.Schedule("08:00")), replyOutcomes(listOf(json("name" to "tool_call", "args" to
            json("name" to "cronjob_manage", "arguments" to json("action" to "create", "schedule" to "8:00"))))))
    }

    /** Hermes' patch lists every file it names as modified, the deleted and moved ones too (tools/file_tools.py, tools/patch_parser.py). */
    @Test fun aFileThatIsGoneGetsNoChip() {
        val patch = json("name" to "patch", "args" to json("mode" to "patch", "patch" to "*** Begin Patch"))
        fun files(vararg answers: JSONObject) = replyOutcomes(answers.map { patch }, answers.map { it.toString() })
        val deleted = json("success" to true, "diff" to "--- a//work/old.kt\n+++ /dev/null", "files_modified" to JSONArray(listOf("/work/old.kt")), "files_deleted" to JSONArray(listOf("/work/old.kt")))
        val written = json("success" to true, "files_modified" to JSONArray(listOf("/work/old.kt", "/work/a.kt")))
        assertEquals("only a deletion: no chip", emptyList<ReplyOutcome>(), files(deleted))
        assertEquals("written, then deleted", listOf(ReplyOutcome.Files(1, listOf("/work/a.kt"))), files(written, deleted))
        assertEquals("deleted, then written again", listOf(ReplyOutcome.Files(2, listOf("/work/old.kt", "/work/a.kt"))), files(deleted, written))
        assertEquals("a moved file is one file, by its new name", listOf(ReplyOutcome.Files(1, listOf("/work/new.kt"))), files(json("success" to true,
            "diff" to "# Moved: /work/old.kt -> /work/new.kt", "files_modified" to JSONArray(listOf("/work/old.kt", "/work/new.kt")))))
    }

    @Test fun learnedNotesBelongToTheirTurnsLastMessageWithSteps() {
        val memory = LearningNote("n1", "Memory updated", 5, "memory", json("content" to "Tea at four"))
        val skill = LearningNote("n2", "Skill 'brief' created", 6, "skill", json("action" to "create", "name" to "brief"))
        val receipt = LearningNote("n3", "once", 7, "approval-receipt")
        val step = json("name" to "memory")
        val messages = listOf(Message("1", "user", "Hi"), Message("2", "assistant", "", tools = listOf(step)), Message("3", "assistant", "Done"),
            learningRow(memory), learningRow(skill), learningRow(receipt), Message("4", "user", "And?"), Message("5", "assistant", "No steps"), learningRow(memory))
        assertEquals(mapOf("2" to listOf(memory, skill)), learnedByOutcomeMessage(messages))
    }

    @Test fun aVibePlaysOnceAMinuteAndNeverInACall() {
        assertTrue(vibeReactionAllowed("vibe", at = 120_000, lastAt = 0, inCall = false))
        assertFalse(vibeReactionAllowed("vibe", at = 130_000, lastAt = 120_000, inCall = false))
        assertFalse(vibeReactionAllowed("vibe", at = 200_000, lastAt = 0, inCall = true))
        assertFalse(vibeReactionAllowed("heart", at = 200_000, lastAt = 0, inCall = false))
    }

    @Test fun historyPresenceReadsInventoryAndFallsBackToItsStream() {
        assertEquals(BeaconPresence.NeedsYou, historyChatPresence(mapOf("one" to "waiting"), "one", ""))
        assertEquals(BeaconPresence.Thinking, historyChatPresence(mapOf("one" to "working"), "one", ""))
        assertEquals(BeaconPresence.Thinking, historyChatPresence(mapOf("one" to "starting"), "one", ""))
        assertEquals(BeaconPresence.Idle, historyChatPresence(emptyMap(), "one", "stream-1"))
        assertEquals(BeaconPresence.Thinking, historyChatPresence(null, "one", "stream-1"))
        assertEquals(BeaconPresence.Idle, historyChatPresence(null, "one", ""))
    }

    @Test fun approvalReceiptNamesTheSavedTargetAndTheAlwaysChoice() {
        val always = LearningNote("r1", "always", 10, "approval-receipt", json("choice" to "always", "target" to "npm test"))
        assertEquals("Always allowed · npm test", approvalReceiptText(always) { it })
        val once = LearningNote("r2", "once", 10, "approval-receipt", json("choice" to "once", "target" to "npm test"))
        assertEquals("Allowed once · npm test", approvalReceiptText(once) { it })
        val denied = LearningNote("r3", "deny", 10, "approval-receipt", json("choice" to "deny", "target" to "npm test"))
        assertEquals("Denied", approvalReceiptText(denied) { it })
        assertEquals("T:Always allowed · npm test", approvalReceiptText(always) { "T:$it" })
    }

    @Test fun aLongScheduleNameIsCutInItsOwnWordsAndTheOldRawLineStillReadsAsIt() {
        // H1 (25 Dec): a name of 150 characters, with brackets and quotes of its own, cut where a person reads - never through the tool's name.
        val head = "Harbour watch (night shift) \"tide\" "
        val name = head + "x".repeat(150 - head.length)
        val saved = approvalReceiptTarget(json("command" to "<cronjob_manage> (schedule \"$name\")", "description" to "Hermes' own words"))
        assertEquals("cut at the receipt's own length", 120, saved.length)
        assertTrue("the name's own words, opened as the name: $saved", saved.startsWith("\"$head"))
        assertFalse("no tool name in it: $saved", "cronjob_manage" in saved || "schedule" in saved)
        assertEquals("Allowed once · $saved", approvalReceiptText(LearningNote("h1", "once", 10, "approval-receipt",
            json("choice" to "once", "kind" to "schedule", "target" to saved))) { it })
        // A line saved before the cut was made plain holds the raw command, cut at 120: it still reads as its name, without the cut's own end.
        val old = ("<cronjob_manage> (schedule \"" + name).take(120)
        assertEquals("Allowed once · " + plainApprovalTarget(old), approvalReceiptText(LearningNote("h2", "once", 10, "approval-receipt",
            json("choice" to "once", "target" to old))) { it })
        val drawn = plainApprovalTarget(old)
        assertTrue("the name, cut, and with it its opening quote: $drawn", drawn.startsWith("\"$head"))
        assertFalse("no tool name and no cut-through of it: $drawn", "cronjob_manage" in drawn || "schedule" in drawn)
    }

    @Test fun aPluginsRuleNamesItsDescriptionOrNothingAtAll() {
        // H3 (25 Dec): gate.py:1787 asks a plugin's own rule as "<tool> (plugin approval rule)" - Hermes' words for the rule are no words for a person.
        val rule = json("command" to "<browser_tool> (plugin approval rule)", "description" to "Allow the browser tool to open pages?")
        assertEquals("the description says what it is", "Allow the browser tool to open pages?", approvalReceiptTarget(rule))
        assertEquals("and nothing when the description is Hermes' own words",
            "", approvalReceiptTarget(json("command" to "<browser_tool> (plugin approval rule)", "description" to "plugin approval rule")))
        assertEquals("nothing at all, with no description", "", approvalReceiptTarget(json("command" to "<browser_tool> (plugin approval rule)")))
        assertEquals("nor when the rule gave no reason and Hermes filled in the tool's name", "",
            approvalReceiptTarget(json("command" to "<browser_tool> (plugin approval rule)", "description" to "Plugin requires approval for browser_tool")))
        // Lines saved by the version that drew the rule's own words name nothing either.
        assertEquals("Allowed once", approvalReceiptText(LearningNote("h3", "once", 10, "approval-receipt",
            json("choice" to "once", "target" to "<browser_tool> (plugin approval rule)"))) { it })
        assertEquals("Allowed once", approvalReceiptText(LearningNote("h4", "once", 10, "approval-receipt",
            json("choice" to "once", "target" to "plugin approval rule"))) { it })
    }

    @Test fun approvalReceiptKeepsNoToolNameInBrackets() {
        // F4: the phone run's line, saved raw by the version that answered it (tools/cronjob_consent.py:555).
        val schedule = LearningNote("r4", "once", 10, "approval-receipt",
            json("choice" to "once", "kind" to "schedule", "target" to "<cronjob_manage> (schedule \"Send the owner one line: the harbour lamp is lit.\")"))
        assertEquals("Allowed once · \"Send the owner one line: the harbour lamp is lit.\"", approvalReceiptText(schedule) { it })
        // Any other command keeps its own words, still without the tool's name.
        assertEquals("Allowed once · change \"Nightly\"",
            approvalReceiptText(LearningNote("r5", "once", 10, "approval-receipt", json("choice" to "once", "target" to "<cronjob_manage> (change \"Nightly\")"))) { it })
        // A tool's name alone is no words at all: the line falls back to what it would say without a target.
        assertEquals("Always allowed",
            approvalReceiptText(LearningNote("r6", "always", 10, "approval-receipt", json("choice" to "always", "target" to "<cronjob_manage>"))) { it })
        // A plain command is left as it is, brackets in it included.
        assertEquals("Allowed once · echo <hi>", approvalReceiptText(LearningNote("r7", "once", 10, "approval-receipt", json("choice" to "once", "target" to "echo <hi>"))) { it })
    }

    @Test fun waitingChangesCarryTheirOwnIdAndDecision() {
        val note = LearningNote("call-1:0", "Memory tidy-up is waiting", 10, "memory",
            json("action" to "staged", "pending_id" to "mem-42", "target" to "memory", "description" to "Remove 2 entries"))
        val change = waitingChange(note)!!
        assertEquals("mem-42", change.id)
        assertEquals("memory", change.subsystem)
        assertEquals("approve", pendingDecision(change, approve = true).string("decision"))
        assertEquals("discard", pendingDecision(change, approve = false).string("decision"))
        assertNull(waitingChange(LearningNote("x", "No id", 10, "memory")))
        assertNull(waitingChange(LearningNote("x", "Bad id", 10, "memory", json("pending_id" to "bad id!"))))
    }

    @Test fun refusedWaitingChangeRemainsActionable() {
        val note = LearningNote("n", "Waiting", 10, "memory", json("decision_pending" to true))
        assertFalse(decodeLearningNotes(encodeLearningNotes(listOf(note))).single().detail.optBoolean("decision_pending"))
        for (response in listOf(json("ok" to false, "message" to "Failed"), json())) {
            val result = decidedLearningNote(note, response, true)
            assertEquals("Waiting", result.text)
            assertEquals("", noteDecision(result))
            assertFalse(result.detail.optBoolean("decision_pending"))
        }
        assertEquals("applied", noteDecision(decidedLearningNote(note, json("ok" to true), true)))
        assertEquals("discarded", noteDecision(decidedLearningNote(note, json("ok" to true), false)))
    }

    @Test fun decidedWaitingChangeKeepsHermesSentenceForTheCard() {
        val spoken = "Skill 'daily-brief' is waiting for your OK."
        val note = LearningNote("decide-429", spoken, 10, "skill", json("pending_id" to "skill-1", "name" to "daily-brief", "action" to "staged"))
        val applied = decidedLearningNote(note, json("ok" to true, "message" to "Applied daily-brief"), approve = true)
        assertEquals(spoken, applied.text)
        assertEquals("applied", noteDecision(applied))
        assertEquals("Applied daily-brief", applied.detail.string("answer"))
        val discarded = decidedLearningNote(note, json("ok" to true), approve = false)
        assertEquals(spoken, discarded.text)
        assertEquals("discarded", noteDecision(discarded))
    }

    /**
     * S1 (25 Dec 2026): a watch refused at the door asked every 5 s for as long as the page was up, and bought no live mark with it (the
     * run's "1-2 refused every ~10 s" tail). Each failure in a row now waits longer, 30 s at most, and one answer starts its 1 s again.
     */
    @Test fun aWatchThatKeepsFailingAsksLessAndLessAndASuccessStartsAgain() = runBlocking {
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 30_000L, 30_000L), (1..5).map(::watchFailurePause))
        val waits = mutableListOf<Long>()
        var reads = 0
        watchWorkingChatProfile(read = {
            reads++
            if (reads <= 5) throw java.io.IOException("refused at the door") else throw ApiFailure(-32601, "method not found")
        }, publish = {}, now = { 0L }, sleep = { waits += it })
        assertEquals(listOf(5_000L, 10_000L, 20_000L, 30_000L, 30_000L), waits)
        // One answer in the middle: the pause after it is the success pause, not the next failure pause.
        val mixed = mutableListOf<Long>()
        var n = 0
        watchWorkingChatProfile(read = {
            n++
            when (n) {
                1, 2 -> throw java.io.IOException("refused at the door")
                3 -> json("sessions" to JSONArray())
                4 -> throw java.io.IOException("refused at the door")
                else -> throw ApiFailure(-32601, "method not found")
            }
        }, publish = {}, now = { 0L }, sleep = { mixed += it })
        assertEquals(listOf(5_000L, 10_000L, 1_000L, 5_000L), mixed)
    }
}
