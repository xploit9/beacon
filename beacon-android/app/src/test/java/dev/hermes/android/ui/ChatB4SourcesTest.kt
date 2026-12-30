package dev.hermes.android.ui

import dev.hermes.android.Message
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChatB4SourcesTest {
    private fun result(shape: String): String {
        val hits = JSONArray()
            .put(JSONObject().put("title", "Example one").put("url", "https://example.com/one"))
            .put(JSONObject().put("name", "Example two").put("link", "https://example.com/two"))
        return when (shape) {
            "data.web" -> JSONObject().put("success", true).put("data", JSONObject().put("web", hits)).toString()
            "results" -> JSONObject().put("results", hits).toString()
            "organic" -> JSONObject().put("organic", hits).toString()
            else -> JSONObject().put("items", hits).toString()
        }
    }

    @Test fun realHermesSearchShapesBecomeSafeSources() {
        for (shape in listOf("data.web", "results", "organic", "items")) {
            val sources = parseSearchSources("web_search", result(shape))
            assertEquals(shape, 2, sources.size)
            assertEquals("Example one", sources[0].title)
            assertEquals("https://example.com/one", sources[0].url)
            assertEquals("example.com", sources[0].host)
        }
        assertTrue(parseSearchSources("web_search", "not json").isEmpty())
        assertTrue(parseSearchSources("web_search", JSONObject().put("results", JSONArray().put(JSONObject().put("title", "bad").put("url", "javascript:alert(1))"))).toString()).isEmpty())
        assertTrue(parseSearchSources("web_search", JSONObject().put("results", JSONArray().put(JSONObject().put("title", "bad").put("url", "https://user:pass@example.com/"))).toString()).isEmpty())
    }

    @Test fun noFoldedResultsMeansNoSourceScan() {
        val history = object : AbstractList<Message>() {
            override val size = 200
            override fun get(index: Int): Message = error("No source can be attached without a result")
        }
        assertTrue(searchSourcesByMessage(history, emptyMap()).isEmpty())
    }

    @Test fun sourcesFollowTheFinalAnswerAcrossToolOnlyRounds() {
        val call = JSONObject().put("name", "web_search").put("tool_call_id", "call-1")
        val tools = Message(id = "tools", role = "assistant", text = "", tools = listOf(call))
        val answer = Message(id = "answer", role = "assistant", text = "The answer")
        val later = Message(id = "later", role = "assistant", text = "Unrelated later answer")
        val folded = mapOf("call-1" to FoldedToolResult("tool-row", result("data.web"), false))
        val byMessage = searchSourcesByMessage(listOf(tools, answer, later), folded)
        assertEquals(listOf("https://example.com/one", "https://example.com/two"), byMessage["answer"]?.map { it.url })
        assertTrue(byMessage["later"].isNullOrEmpty())
    }

    @Test fun runningAnswerDoesNotConsumeSources() {
        val call = JSONObject().put("name", "web_search").put("tool_call_id", "call-1")
        val tools = Message(id = "tools", role = "assistant", text = "", tools = listOf(call))
        val answer = Message(id = "answer", role = "assistant", text = "Partial answer")
        val folded = mapOf("call-1" to FoldedToolResult("tool-row", result("data.web"), false))
        assertTrue(searchSourcesByMessage(listOf(tools, answer), folded, setOf("answer")).isEmpty())
        assertEquals(listOf("https://example.com/one", "https://example.com/two"),
            searchSourcesByMessage(listOf(tools, answer), folded)["answer"]?.map { it.url })
    }

    @Test fun answerChipsAreWiredUnderTheReply() {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main").isDirectory }
        val screen = File(root, "src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText()
        assertTrue("source extraction is connected to the transcript", "searchSourcesByMessage" in screen)
        assertTrue("source chips are tappable", "SearchSourceChips" in screen)
    }
}
