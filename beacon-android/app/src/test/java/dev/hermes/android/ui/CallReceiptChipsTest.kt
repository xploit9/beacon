package dev.hermes.android.ui

import dev.hermes.android.voice.CallToolReceipt
import dev.hermes.android.voice.chipLabel
import dev.hermes.android.voice.endedLabel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallReceiptChipsTest {
    @Test fun historyUsesSavedReceiptsAndOlderServersStayReadable() {
        val row = JSONObject().put("id", "call-1").put("conversation_id", "chat-1").put("started_at", 1)
        val receipt = JSONObject().put("request_id", "r1").put("tool_name", "mcp__notes__search").put("status", "completed")
        val saved = CallHistoryEntry.from(JSONObject(row.toString()).put("tool_receipts", JSONArray().put(receipt)))!!
        assertEquals(listOf("r1"), saved.receipts.map { it.requestId })
        assertEquals("Search · Notes · Complete", saved.receipts.single().endedLabel())
        val carried = JSONObject(receipt.toString()).put("result_present", true)
        val current = CallHistoryEntry.from(JSONObject(row.toString()).put("tool_receipts", JSONArray().put(carried)))!!
        assertEquals("Search · Notes · Complete", current.receipts.single().endedLabel())
        val missing = JSONObject(receipt.toString()).put("result_present", false)
        val unconfirmed = CallHistoryEntry.from(JSONObject(row.toString()).put("tool_receipts", JSONArray().put(missing)))!!
        assertEquals("Not confirmed", unconfirmed.receipts.single().endedLabel())
        assertTrue(CallHistoryEntry.from(row)!!.receipts.isEmpty())
        val response = JSONObject().put("calls", JSONArray().put(JSONObject(row.toString()).put("tool_receipts", JSONArray().put(receipt)))).put("next", "")
        val page = callHistoryPage(response)
        assertEquals(listOf("r1"), CallHistoryEntry.from(page.getJSONArray("calls").getJSONObject(0))!!.receipts.map { it.requestId })
    }

    @Test fun everyTimelineToolStatusSurvivesHistoryParsing() {
        val statuses = listOf("ready", "running", "needs_approval", "transferred", "completed", "failed", "denied", "expired",
            "uncertain", "cancelled", "unavailable", "not_sent", "submission_unconfirmed")
        val saved = JSONArray()
        statuses.forEachIndexed { index, status ->
            val receipt = JSONObject().put("request_id", "r$index").put("tool_name", "mcp__notes__search").put("status", status)
            assertNotNull("The receipt parser must accept $status", CallToolReceipt.from(receipt))
            saved.put(receipt)
        }
        val row = JSONObject().put("id", "call-1").put("conversation_id", "chat-1").put("started_at", 1).put("tool_receipts", saved)
        val history = CallHistoryEntry.from(row)!!
        assertEquals(statuses, history.receipts.map { it.status })
        for (receipt in history.receipts + CallToolReceipt("r", "unknown", "unknown")) {
            assertEquals(receipt.status, receipt.chipLabel() != null, receipt.hasChip)
            assertEquals(receipt.status, receipt.endedLabel() != null, receipt.hasEndedChip)
        }
    }

    /** Row 401: newest first, and one that did not plainly work comes before the ones that did, so the first three never leave it out. */
    @Test fun anEndedCallNamesWhatDidNotWorkFirstThenTheNewest() {
        fun done(id: String) = CallToolReceipt(id, "mcp__notes__search", "completed", hasResult = true)
        assertEquals(listOf("r5", "r4", "r3", "r2", "r1"), endedReceiptChips((1..5).map { done("r$it") }).map { it.requestId })
        val mixed = listOf(CallToolReceipt("failed", "mcp__notes__search", "failed"), done("r2"), CallToolReceipt("unsure", "mcp__notes__search", "completed"), done("r4"), done("r5"))
        assertEquals(listOf("unsure", "failed", "r5", "r4", "r2"), endedReceiptChips(mixed).map { it.requestId })
    }

    @Test fun endedReceiptsHidePendingWorkAndMapUncertainOutcomesHonestly() {
        val running = CallToolReceipt("r1", "mcp__notes__search", "running")
        val approval = CallToolReceipt("r2", "mcp__notes__search", "needs_approval")
        val unconfirmed = CallToolReceipt("r3", "mcp__notes__search", "submission_unconfirmed")
        val completed = CallToolReceipt("r4", "mcp__notes__search", "completed", hasResult = true)
        assertEquals("Search · Notes", running.chipLabel())
        assertNull("A running receipt is not What I did", running.endedLabel())
        assertNull(approval.endedLabel())
        assertEquals(listOf("r3", "r4"), endedReceiptChips(listOf(running, approval, unconfirmed, completed)).map { it.requestId })
        assertEquals("Not confirmed", unconfirmed.endedLabel())
        assertEquals("Not sent", CallToolReceipt("r5", "mcp__notes__search", "not_sent").endedLabel())
        assertEquals("Unavailable", CallToolReceipt("r6", "mcp__notes__search", "unavailable").endedLabel())
        assertEquals("Handed off", CallToolReceipt("r7", "mcp__notes__search", "transferred").endedLabel())
        assertEquals("Search · Notes · Complete", completed.endedLabel())
        assertEquals("Not confirmed", CallToolReceipt("r8", "mcp__notes__search", "completed").endedLabel())
        val phoneInUse = CallToolReceipt("r10", "mcp__notes__search", "failed", phoneInUse = true)
        assertEquals("You're using the phone", phoneInUse.chipLabel())
        assertEquals("Search · Notes · Failed", phoneInUse.endedLabel())
        assertEquals(CallToolEndBadge.Attention, callToolEndBadge(unconfirmed))
        assertEquals(CallToolEndBadge.Attention, callToolEndBadge(CallToolReceipt("r9", "mcp__notes__search", "transferred")))
    }
}
