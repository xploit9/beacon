package dev.hermes.android.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import dev.hermes.android.ChatAlert
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import org.json.JSONObject

/** The proactive rule Hermes matched for a chat alert, from the rules the chat's settings already loaded. */
internal fun matchedAlertRule(proactive: JSONObject?, ruleId: String): JSONObject? = proactive?.rows("rules")
    ?.firstOrNull { it.string("id") == ruleId && it.string("text").isNotBlank() }

/** Row 141: a Why this? request for [alert], or null when an older Hermes sent no rule_id or the rule is gone. */
internal fun alertWhyRequest(alert: ChatAlert, proactive: JSONObject?): EmailRuleRequest? =
    matchedAlertRule(proactive, alert.ruleId)?.let { rule ->
        EmailRuleRequest(alert.noticeId, rule.string("action"), ruleId = alert.ruleId, ruleText = rule.string("text"))
    }

/** The Why this? action on an alert; nothing is drawn when no matched rule is known. */
@Composable internal fun AlertWhyButton(request: EmailRuleRequest?, onOpen: (EmailRuleRequest) -> Unit) {
    if (request == null) return
    TextButton(onClick = { onOpen(request) }, modifier = Modifier.padding(top = 2.dp).testTag("alert-why:${request.noticeId}")) { Text(uiText("Why this?")) }
}

/** The loaded proactive rules with [ruleId]'s words replaced by what the owner saved, so Why this? reads them back at once. */
internal fun proactiveRuleTextEdited(proactive: JSONObject, ruleId: String, text: String): JSONObject {
    val copy = JSONObject(proactive.toString())
    val rules = copy.optJSONArray("rules") ?: return copy
    for (index in 0 until rules.length()) rules.optJSONObject(index)?.takeIf { it.string("id") == ruleId }?.put("text", text)
    return copy
}
