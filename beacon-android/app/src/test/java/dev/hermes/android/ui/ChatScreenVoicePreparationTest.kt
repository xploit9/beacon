package dev.hermes.android.ui

import dev.hermes.android.Message
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatScreenVoicePreparationTest {
    @Test fun openingAPlainConversationReadsEachStoredRoleOnlyForTheTitleCheck() {
        var reads = 0
        val rows = List(200) { index ->
            object : JSONObject() {
                init { put("role", if (index % 2 == 0) "user" else "assistant") }
                override fun optString(key: String?, defaultValue: String?): String {
                    if (key == "role") reads++
                    return super.optString(key, defaultValue)
                }
            }
        }
        val cards = rows.mapIndexed { index, row -> Message(index.toString(), row.getString("role"), "words") }
        val folded = foldToolResults(rows, cards)
        assertTrue(folded.byCallId.isEmpty() && folded.foldedMessageIds.isEmpty())
        assertTrue(toolResultTitles(rows).isEmpty())
        assertEquals(rows.size, reads)
    }

    @Test fun matchedToolResultsFoldIntoCallsAndUnmatchedStayVisible() {
        val messages = listOf(
            JSONObject().put("id", "assistant-1").put("role", "assistant").put("tool_calls", JSONArray().put(JSONObject().put("id", "call-1"))),
            JSONObject().put("id", "result-1").put("role", "tool").put("tool_call_id", "call-1").put("content", "saved result"),
            JSONObject().put("id", "orphan-1").put("role", "function").put("tool_call_id", "missing-call").put("content", "legacy result"),
        )
        val cards = listOf(
            Message("assistant-1", "assistant", "", tools = listOf(JSONObject().put("id", "call-1"))),
            Message("result-1", "tool", "saved result"),
            Message("orphan-1", "function", "legacy result"),
        )
        val folded = foldToolResults(messages, cards)

        assertEquals(setOf("result-1"), folded.foldedMessageIds)
        assertEquals("saved result", folded.byCallId["call-1"]?.content)
        assertEquals(null, folded.byCallId["missing-call"])
        assertEquals(false, "orphan-1" in folded.foldedMessageIds)
    }

    @Test fun ambiguousOrImageToolResultsStayVisible() {
        val messages = listOf(
            JSONObject().put("id", "assistant-1").put("role", "assistant"),
            JSONObject().put("id", "twin-a").put("role", "tool").put("tool_call_id", "call-twin").put("content", "first"),
            JSONObject().put("id", "twin-b").put("role", "tool").put("tool_call_id", "call-twin").put("content", "second"),
            JSONObject().put("id", "image-result").put("role", "tool").put("tool_call_id", "call-image").put("content", "screenshot"),
        )
        val cards = listOf(
            Message("assistant-1", "assistant", "", tools = listOf(JSONObject().put("id", "call-twin"), JSONObject().put("id", "call-image"))),
            Message("twin-a", "tool", "first"),
            Message("twin-b", "tool", "second"),
            Message("image-result", "tool", "screenshot", attachments = listOf(JSONObject().put("kind", "image").put("url", "/api/media/shot.png"))),
        )
        val folded = foldToolResults(messages, cards)

        assertEquals(emptySet<String>(), folded.foldedMessageIds)
        assertEquals(emptyMap<String, FoldedToolResult>(), folded.byCallId)
    }

    @Test fun explicitToolCallIdTakesPrecedenceWhenLinkingAStoredResult() {
        val tool = JSONObject().put("id", "other-id").put("tool_call_id", "call-1")
        assertEquals("call-1", toolCallResultId(tool))
    }

    @Test fun toolCallMetaToolShowsTheToolHermesRan() {
        fun call(name: String, arguments: String) = JSONObject().put("type", "function").put("function", JSONObject().put("name", name).put("arguments", arguments))
        assertEquals("Call you", toolCardName(call("tool_call", "{\"name\":\"beacon_call_user\",\"arguments\":{}}")))
        assertEquals("List calendar events · Personal", toolCardName(JSONObject().put("name", "mcp__personal__list_calendar_events")))
        assertEquals("Search emails", toolCardName(JSONObject().put("name", "mcp__tool_gateway_meeting__search_emails")))
        // Hermes reports only its own server-held keys; a phone-held key still allows the call.
        assertTrue(voiceCallsOffered(JSONObject().put("optional_features", JSONObject().put("plugin", "available")).put("voice", JSONObject().put("available", false))))
        assertFalse(voiceCallsOffered(JSONObject().put("optional_features", JSONObject().put("plugin", "absent"))))
        assertEquals("Describe a tool", toolCardName(call("tool_describe", "{\"names\":[\"beacon_call_user\"]}")))
        assertEquals("Tool call", toolCardName(call("tool_call", "not json")))
        assertEquals("Tool call", toolCardName(call("tool_call", "{\"name\":\"<script>\"}")))
        assertEquals("Web search", toolCardName(JSONObject().put("name", "web_search")))
    }

    @Test fun toolResultRowsAreTitledAfterTheStoredToolName() {
        val rows = listOf(
            JSONObject().put("id", 19784).put("role", "tool").put("tool_name", "terminal"),
            JSONObject().put("id", 19776).put("role", "tool").put("tool_name", "hindsight_recall"),
            JSONObject().put("id", 19777).put("role", "tool").put("tool_name", "<b>x</b>"),
            JSONObject().put("id", 19778).put("role", "assistant").put("tool_name", "ignored"),
        )
        val titles = toolResultTitles(rows) { if (it == "Run command") "Ejecutar comando" else "Unexpected translation" }
        assertEquals("Ejecutar comando", titles["19784"])
        assertEquals("Hindsight recall", titles["19776"])
        assertEquals(setOf("19784", "19776"), titles.keys)
    }
}
