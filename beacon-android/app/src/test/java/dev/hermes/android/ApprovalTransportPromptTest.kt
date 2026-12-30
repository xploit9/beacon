package dev.hermes.android

import dev.hermes.android.core.json
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Row 291: the Beacon chat sees the plugin transport's pending approvals beside Hermes' own queue. */
class ApprovalTransportPromptTest {
    @Test fun aFailedHermesPollNeverReplacesHermesWithTransportOnlyApprovals() {
        val transport = json("pending" to json("approval_id" to "a", "_transport" to true), "waiting" to JSONArray())
        assertNull(approvalPromptsWith(null, transport))
    }

    @Test fun aTransportApprovalIsPendingWhenHermesAnsweredEmpty() {
        val transport = json("pending" to json("approval_id" to "a", "_transport" to true), "waiting" to JSONArray())
        val merged = approvalPromptsWith(json("pending" to org.json.JSONObject.NULL, "waiting" to JSONArray()), transport)!!
        assertEquals("a", merged.getJSONObject("pending").getString("approval_id"))
        assertEquals(0, merged.getJSONArray("waiting").length())
    }

    @Test fun hermesWaitingApprovalsStayAheadOfTheTransportOne() {
        val hermes = json("pending" to json("approval_id" to "h1"), "waiting" to JSONArray(listOf(json("approval_id" to "h2"))))
        val transport = json("pending" to json("approval_id" to "t1"), "waiting" to JSONArray())
        val merged = approvalPromptsWith(hermes, transport)!!
        assertEquals("h1", merged.getJSONObject("pending").getString("approval_id"))
        assertEquals(listOf("h2", "t1"), merged.getJSONArray("waiting").let { rows -> List(rows.length()) { rows.getJSONObject(it).getString("approval_id") } })
    }

    @Test fun noTransportLeavesHermesUnchanged() {
        val hermes = json("pending" to json("approval_id" to "h1"), "waiting" to JSONArray())
        assertEquals(hermes, approvalPromptsWith(hermes, null))
        assertNull(approvalPromptsWith(null, null))
        assertEquals(hermes, approvalPromptsWith(hermes, json("pending" to org.json.JSONObject.NULL, "waiting" to JSONArray())))
    }
}
