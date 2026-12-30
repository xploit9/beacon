package dev.hermes.android

import dev.hermes.android.core.json
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningReadMergeTest {
    @Test fun aSavedPersistentChatKeepsItsLevelAndCanAlignToAModelWithoutIt() {
        val row = json("model" to "gpt-6.3-astra", "model_provider" to "openai-codex")
        val saved = json("value" to "persistent")
        val current = reloadedEffort(ChatState(sessionId = "other"), "astra-chat", row, saved)
        assertEquals("persistent", current)
        assertEquals("persistent", supportedReasoningEffort(current, listOf("high", "ultra", "persistent")))
        assertEquals("ultra", supportedReasoningEffort(current, listOf("high", "ultra")))
    }

    /** Row 489: Hermes' row of a messenger chat names no level. The one its frame named is saved over the profile's and shown by every later render. */
    @Test fun aMessengerChatKeepsTheLevelItsFrameNamed() {
        val row = json("source" to "telegram", "model" to "model-a", "model_provider" to "provider-a")
        val saved = json("value" to "low", "options" to JSONArray(listOf("low", "high")), "known" to true)
        mergeReasoningRead(saved, json("value" to "high"), newer = true, capabilitiesNewer = false)
        assertEquals(2, saved.getJSONArray("options").length())
        assertEquals("the open chat", "high", reloadedEffort(ChatState(sessionId = "chat-a", raw = row, sessionReasoningEffort = "high"), "chat-a", row, saved))
        assertEquals("opened again", "high", reloadedEffort(ChatState(sessionId = "chat-b", sessionReasoningEffort = "low"), "chat-a", row, saved))
    }

    @Test fun lateCapabilitiesKeepTheNewerLevelAndAllCapabilityFlags() {
        val level = json("value" to "high")
        val options = json("value" to "low", "options" to JSONArray(listOf("none", "low")), "known" to true,
            "reasoning_efforts_declared" to true, "can_disable_reasoning" to false)
        mergeReasoningRead(level, options, newer = false)
        assertEquals("high", level.getString("value"))
        assertEquals(2, level.getJSONArray("options").length())
        assertTrue(level.getBoolean("reasoning_efforts_declared"))
        assertFalse(level.getBoolean("can_disable_reasoning"))
    }

    @Test fun anOlderFullCapabilityResponseKeepsTheNewerCapabilitiesAndFlags() {
        val newer = json("value" to "high", "options" to JSONArray(listOf("low", "high", "max")), "known" to true,
            "reasoning_efforts_declared" to true, "can_disable_reasoning" to false)
        val older = json("value" to "low", "options" to JSONArray(listOf("none", "low")), "known" to true,
            "reasoning_efforts_declared" to false, "can_disable_reasoning" to true)
        mergeReasoningRead(newer, older, newer = false)
        assertEquals("high", newer.getString("value"))
        assertEquals(3, newer.getJSONArray("options").length())
        assertEquals("max", newer.getJSONArray("options").getString(2))
        assertTrue(newer.getBoolean("known"))
        assertTrue(newer.getBoolean("reasoning_efforts_declared"))
        assertFalse(newer.getBoolean("can_disable_reasoning"))
    }

    @Test fun lateFullCapabilitiesReplaceCachedFlagsAfterANewerLevelOnlyRead() {
        val answer = json("value" to "low", "options" to JSONArray(listOf("none")), "known" to true,
            "reasoning_efforts_declared" to false, "can_disable_reasoning" to true)
        mergeReasoningRead(answer, json("value" to "high"), newer = true, capabilitiesNewer = false)
        assertEquals("high", answer.getString("value"))
        assertEquals(1, answer.getJSONArray("options").length())
        assertEquals("none", answer.getJSONArray("options").getString(0))
        val full = json("value" to "low", "options" to JSONArray(listOf("low", "medium", "high")), "known" to true,
            "reasoning_efforts_declared" to true, "can_disable_reasoning" to false)
        mergeReasoningRead(answer, full, newer = false, capabilitiesNewer = true)
        assertEquals("high", answer.getString("value"))
        assertEquals(3, answer.getJSONArray("options").length())
        assertEquals("medium", answer.getJSONArray("options").getString(1))
        assertTrue(answer.getBoolean("reasoning_efforts_declared"))
        assertFalse(answer.getBoolean("can_disable_reasoning"))
    }
}
