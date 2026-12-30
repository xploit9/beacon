package dev.hermes.android.ui

import dev.hermes.android.core.json
import dev.hermes.android.data.savedChatIds
import dev.hermes.android.readProfileSessions
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The cold-start JSON reads stay off the frame and keep their old answer. */
class StartupJsonColdStartTest {
    @Test fun profileSessionsCopyAndShapeOnDefault() = runBlocking {
        val threads = mutableListOf<String>()
        val answer = object : JSONObject() {
            init { put("sessions", JSONArray().put(json("id" to "chat-a"))) }
            override fun optJSONArray(name: String): JSONArray? {
                if (name == "sessions") threads += Thread.currentThread().name
                return super.optJSONArray(name)
            }
        }
        val (rows, unreadable) = readProfileSessions(listOf("work"), allProfiles = true, current = { true }) { answer }
        assertEquals(1, rows.size)
        assertEquals("work", rows.single().getString("profile"))
        assertNotEquals(Thread.currentThread().name, threads.single())
        assertTrue(unreadable.isEmpty())
    }

    @Test fun savedChatIdsKeepsItsIdsAndPointers() = runBlocking {
        val index = """{"sessions":[{"session_id":"chat-a"},{"id":"chat-b"},{"session_id":""}]}"""
        assertEquals(setOf("chat-a", "chat-b", "open-1"), savedChatIds(index, listOf("open-1", null)))
        assertEquals(setOf("p"), savedChatIds("{not json", listOf("p")))
        assertEquals(setOf("only-pointer"), savedChatIds(null, listOf("only-pointer")))
    }
}
