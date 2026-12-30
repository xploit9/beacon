package dev.hermes.android.ui

import dev.hermes.android.ChatAlert
import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Row 141: a chat alert keeps its matched rule id; Why this is offered only while that rule is known and opens its editable words. */
class ProactiveAlertWhyTest {
    private val ruleId = "a".repeat(32)
    private val proactive = json("rules" to JSONArray().put(
        json("id" to ruleId, "text" to "Sent by Daniel Reyes", "action" to "important", "enabled" to true),
    ).put(
        json("id" to "b".repeat(32), "text" to "Sent by Someone Else", "action" to "call", "enabled" to true),
    ))

    @Test fun anAlertKeepsOnlyAWellFormedRuleId() {
        assertEquals(ruleId, ChatAlert.from(json("notice_id" to "n1", "text" to "Synthetic alert", "rule_id" to ruleId))!!.ruleId)
        assertEquals("", ChatAlert.from(json("notice_id" to "n2", "text" to "Synthetic alert"))!!.ruleId)
        assertEquals("", ChatAlert.from(json("notice_id" to "n3", "text" to "Synthetic alert", "rule_id" to "default"))!!.ruleId)
        assertEquals("", ChatAlert.from(json("notice_id" to "n4", "text" to "Synthetic alert", "rule_id" to "A".repeat(32)))!!.ruleId)
    }

    @Test fun whyThisUsesTheMatchedRuleAndStaysHiddenForOldOrMissingRules() {
        val alert = ChatAlert("n1", "Synthetic alert", "Github", 1, 2, ruleId = ruleId)
        val request = alertWhyRequest(alert, proactive)!!
        assertEquals(EmailRuleRequest("n1", "important", ruleId, "Sent by Daniel Reyes"), request)
        assertNull(alertWhyRequest(alert.copy(ruleId = ""), proactive))
        assertNull(alertWhyRequest(alert.copy(ruleId = "c".repeat(32)), proactive))
        assertNull(alertWhyRequest(alert, null))
    }

    @Test fun savingTheEditedRuleUpdatesTheRulesShownWithoutChangingTheOthers() {
        val updated = proactiveRuleTextEdited(proactive, ruleId, "Sent by Daniel or Maya")
        assertEquals("Sent by Daniel or Maya", updated.rows("rules")[0].getString("text"))
        assertEquals("Sent by Someone Else", updated.rows("rules")[1].getString("text"))
        assertEquals("Sent by Daniel Reyes", proactive.rows("rules")[0].getString("text"))
        assertNotNull(alertWhyRequest(ChatAlert("n1", "Synthetic alert", "Github", 1, 2, ruleId = ruleId), updated))
    }
}
