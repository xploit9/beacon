package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Test

class BackgroundTurnEventsTest {
    @Test fun helperAndProcessEventsKeepTheirParentTurn() {
        val helper = backgroundHelperEvent(BackgroundActivitySummary(), json("event" to "subagent.start", "subagent_id" to "helper",
            "goal" to "Synthetic", "turn_admission_id" to "turn-a"))
        assertEquals("turn-a", helper.items.single().turnAdmissionId)
        val process = backgroundProcessEvent(BackgroundActivitySummary(processes = 1,
            items = listOf(BackgroundActivityItem("process:one", "Background process", "Synthetic", "Running"))),
            json("event" to "agent.terminal.output", "process_id" to "one", "chunk" to "latest\n", "turn_admission_id" to "turn-a"))
        assertEquals("turn-a", process.items.single().turnAdmissionId)
        val closed = backgroundProcessEvent(process, json("event" to "terminal.close", "process_id" to "one"))
        assertEquals("turn-a", closed.items.single().turnAdmissionId)
    }

    @Test fun rosterRowsKeepTheirParentTurn() {
        val roster = json("subagents" to JSONArray().put(json("subagent_id" to "helper", "goal" to "Synthetic", "status" to "running", "turn_admission_id" to "turn-a")),
            "delegations" to JSONArray().put(json("delegation_id" to "d", "goal" to "Synthetic", "status" to "failed", "turn_admission_id" to "turn-b")))
        val processes = json("processes" to JSONArray().put(json("session_id" to "build", "command" to "Synthetic build", "status" to "running", "turn_admission_id" to "turn-c")))
        val activity = conversationBackgroundActivity(roster, processes)
        assertEquals(mapOf("agent:helper" to "turn-a", "delegation:d:0" to "turn-b", "process:build" to "turn-c"), activity.items.associate { it.id to it.turnAdmissionId })
    }

    @Test fun turnActivitySelectsItsOwnHelpersFirstThenProcesses() {
        val helper = BackgroundActivityItem("agent:helper", "Helper task", "Synthetic", "Running", turnAdmissionId = "turn-a")
        val process = BackgroundActivityItem("process:one", "Background process", "Synthetic build", "Running", turnAdmissionId = "turn-a")
        val other = BackgroundActivityItem("agent:other", "Helper task", "Other", "Running", turnAdmissionId = "turn-b")
        assertEquals(listOf("agent:helper", "process:one"), turnActivityItems(listOf(process, other, helper), "turn-a").map { it.id })
        assertEquals(emptyList<String>(), turnActivityItems(listOf(helper, process), "").map { it.id })
    }

    @Test fun storedTurnGetsAdmissionFromItsOwnUserRow() {
        val rows = listOf(
            json("role" to "user", "platform_message_id" to "turn-a"),
            json("role" to "assistant"),
            json("role" to "user"),
            json("role" to "assistant"),
        )
        assertEquals("turn-a", turnAdmissionForMessage(rows, 1))
        assertEquals("", turnAdmissionForMessage(rows, 3))
    }

    @Test fun helperEventsKeepProgressAndWrittenFilesOnOneRow() {
        val start = backgroundHelperEvent(BackgroundActivitySummary(), json("event" to "subagent.start", "subagent_id" to "helper", "goal" to "Synthetic"))
        val progress = backgroundHelperEvent(start, json("event" to "subagent.tool", "subagent_id" to "helper", "tool_count" to 12, "tool_name" to "web_search"))
        val done = backgroundHelperEvent(progress, json("event" to "subagent.complete", "subagent_id" to "helper", "status" to "completed", "files_written" to JSONArray(listOf("/example/a.txt", "/example/b.txt"))))
        assertEquals(1, done.items.size)
        assertEquals(12, done.items.single().steps)
        assertEquals(listOf("/example/a.txt", "/example/b.txt"), done.items.single().filesWritten)
        assertEquals("Completed", done.items.single().status)
    }
    @Test fun processOutputAndCloseOnlyChangeTheNamedProcess() {
        val first = BackgroundActivityItem("process:one", "Background process", "Synthetic", "Running", outputTail = "first\n")
        val other = BackgroundActivityItem("process:two", "Background process", "Other", "Running")
        val start = BackgroundActivitySummary(processes = 2, items = listOf(first, other))
        val output = backgroundProcessEvent(start, json("event" to "agent.terminal.output", "process_id" to "one", "chunk" to "latest\n"))
        assertEquals("first\nlatest\n", output.items.first().outputTail)
        assertEquals(other, output.items.last())
        val ended = backgroundProcessEvent(output, json("event" to "terminal.close", "process_id" to "one"))
        assertEquals(true, ended.items.first().terminalClosed)
        assertEquals("Running", ended.items.first().status)
        assertEquals(2, ended.processes)
        assertEquals(ended, backgroundProcessEvent(ended, json("event" to "terminal.close", "process_id" to "missing")))
    }
}
