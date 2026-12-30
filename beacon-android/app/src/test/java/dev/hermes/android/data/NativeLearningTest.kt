package dev.hermes.android.data

import androidx.lifecycle.SavedStateHandle
import dev.hermes.android.clearLearningOpen
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.learningOpenTouched
import dev.hermes.android.rememberLearningOpen
import dev.hermes.android.rememberLearningOpenTouched
import dev.hermes.android.ui.askedNote
import dev.hermes.android.ui.noteDigest
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class NativeLearningTest {
    private fun client(answer: (Request) -> Pair<Int, JSONObject>, requests: MutableList<Request> = CopyOnWriteArrayList()): BeaconClient =
        BeaconClient(
            AuthContext("https://learning.synthetic.example", emptyList(), owner = "synthetic-owner", profile = "default", backend = "hermes-dashboard", nativeProvider = "basic"),
            null,
        ) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                requests += request
                val (code, body) = answer(request)
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Synthetic")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }

    private fun requestBody(request: Request): JSONObject {
        val buffer = Buffer()
        request.body?.writeTo(buffer)
        val raw = buffer.readUtf8()
        return if (raw.isBlank()) JSONObject() else JSONObject(raw)
    }

    @Test fun timelineParsesRealFieldsSafelyAndOrdersNewestFirst() {
        val graph = parseLearningGraph(json(
            "nodes" to JSONArray()
                .put(json("id" to "newer", "label" to "Newer", "kind" to "skill", "timestamp" to 1_766_000_000L, "pinned" to true))
                .put(json("id" to "tie-b", "label" to "Tie B", "kind" to "skill", "timestamp" to 1_765_500_000L))
                .put(json("id" to "tie-a", "label" to "Tie A", "kind" to "skill", "timestamp" to 1_765_500_000L))
                .put(json("id" to "older", "label" to "Older", "kind" to "memory", "timestamp" to "1765000000.9"))
                .put(json("id" to "badfields", "label" to "Bad fields", "kind" to "memory", "timestamp" to -5, "pinned" to "true"))
                .put(json("id" to "invalid", "label" to "Invalid", "kind" to "skill", "timestamp" to "NaN"))
                .put(json("id" to "missing-a", "label" to "Missing A", "kind" to "skill"))
                .put(json("id" to "old", "label" to "Old payload", "kind" to "memory"))
        ))
        val byId = graph.nodes.associateBy { it.id }
        assertEquals(1_766_000_000L, byId.getValue("newer").timestamp)
        assertTrue(byId.getValue("newer").pinned)
        assertEquals(1_765_000_000L, byId.getValue("older").timestamp)
        assertFalse(byId.getValue("badfields").pinned)
        assertNull(byId.getValue("badfields").timestamp)
        assertNull(byId.getValue("invalid").timestamp)
        assertFalse(byId.getValue("old").pinned)
        assertNull(byId.getValue("old").timestamp)

        assertEquals(
            listOf("newer", "tie-a", "tie-b", "older", "badfields", "invalid", "missing-a", "old"),
            learningTimeline(graph.nodes).map { it.id },
        )
        assertEquals(listOf("newer", "tie-a", "tie-b", "older", "badfields", "invalid", "missing-a", "old"),
            learningTimeline(graph.nodes.reversed()).map { it.id })

        assertEquals(1L, parseLearningTimestamp(1.9))
        assertEquals(1L, parseLearningTimestamp("1.9"))
        for (bad in listOf<Any?>(null, 0, -1, "0", "NaN", "Infinity", true, "abc", Double.POSITIVE_INFINITY, 253_402_300_800.0)) {
            assertNull("$bad", parseLearningTimestamp(bad))
        }
    }

    @Test fun nodeDetailRequestUsesExactQueryAndOnlyOkTrueDetail() = runBlocking {
        val requests = CopyOnWriteArrayList<Request>()
        var response = json("ok" to true, "label" to "Deploy", "content" to "full content\nsecond line")
        val client = client({ 200 to response }, requests)
        try {
            val detail = loadLearningNode(client, "deploy", "default")
            assertEquals("Deploy", detail?.label)
            assertEquals("full content\nsecond line", detail?.content)
            val request = requests.single()
            assertEquals("GET", request.method)
            assertEquals(LEARNING_NODE_PATH, request.url.encodedPath)
            assertEquals(setOf("id", "profile"), request.url.queryParameterNames)
            assertEquals("deploy", request.url.queryParameter("id"))
            assertEquals("default", request.url.queryParameter("profile"))
            assertNull(request.body)

            response = json("ok" to false, "label" to "Deploy", "content" to "hidden")
            assertNull(loadLearningNode(client, "deploy", "default"))
            response = json("ok" to "true", "label" to "Deploy", "content" to "hidden")
            assertNull(loadLearningNode(client, "deploy", "default"))
            response = json("ok" to true, "label" to "Deploy")
            assertNull(loadLearningNode(client, "deploy", "default"))
        } finally {
            client.closeNative()
        }
    }

    @Test fun saveUsesExactBodyAndOnlyBooleanTrueSucceeds() = runBlocking {
        val requests = CopyOnWriteArrayList<Request>()
        val answers = ArrayDeque(listOf(json("ok" to true), json("ok" to false), json("ok" to "true")))
        val client = client({ 200 to answers.removeFirst() }, requests)
        try {
            val content = "Line one\nLine two with ✓"
            assertTrue(saveLearningNode(client, "memory:memory:0:abcdef", "default", content))
            assertFalse(saveLearningNode(client, "deploy", "default", "draft"))
            assertFalse(saveLearningNode(client, "deploy", "default", "draft"))
            val body = requestBody(requests.first())
            assertEquals("PUT", requests.first().method)
            assertEquals(LEARNING_NODE_PATH, requests.first().url.encodedPath)
            assertTrue(requests.first().url.queryParameterNames.isEmpty())
            assertEquals(setOf("id", "content", "profile"), body.keys().asSequence().toSet())
            assertEquals("memory:memory:0:abcdef", body.getString("id"))
            assertEquals(content, body.getString("content"))
            assertEquals("default", body.getString("profile"))
        } finally {
            client.closeNative()
        }
    }

    @Test fun deleteAndRestoreUseExactShapesAndOnlyBooleanTrueSucceeds() = runBlocking {
        val requests = CopyOnWriteArrayList<Request>()
        var deleteOk = true
        var restoreOk = true
        val client = client({ request ->
            when (request.url.encodedPath) {
                LEARNING_NODE_PATH -> 200 to json("ok" to deleteOk)
                LEARNING_RESTORE_PATH -> 200 to json("ok" to restoreOk)
                else -> 404 to json("detail" to "Unexpected route")
            }
        }, requests)
        try {
            assertTrue(deleteLearningNode(client, "deploy", "default"))
            deleteOk = false
            assertFalse(deleteLearningNode(client, "deploy", "default"))
            assertTrue(restoreLearningSkill(client, "deploy"))
            restoreOk = false
            assertFalse(restoreLearningSkill(client, "deploy"))

            val delete = requests[0]
            assertEquals("DELETE", delete.method)
            assertEquals(LEARNING_NODE_PATH, delete.url.encodedPath)
            assertTrue(delete.url.queryParameterNames.isEmpty())
            val deleteBody = requestBody(delete)
            assertEquals(setOf("id", "profile"), deleteBody.keys().asSequence().toSet())
            assertEquals("deploy", deleteBody.getString("id"))
            assertEquals("default", deleteBody.getString("profile"))

            val restore = requests[2]
            assertEquals("POST", restore.method)
            assertEquals(LEARNING_RESTORE_PATH, restore.url.encodedPath)
            assertEquals(setOf("beacon_profile"), restore.url.queryParameterNames)
            assertEquals("default", restore.url.queryParameter("beacon_profile"))
            val restoreBody = requestBody(restore)
            assertEquals(setOf("name"), restoreBody.keys().asSequence().toSet())
            assertEquals("deploy", restoreBody.getString("name"))
        } finally {
            client.closeNative()
        }
    }

    @Test fun policyAllowsOnlyExactLearningRoutesMethodsQueriesAndBodies() {
        for (method in listOf("GET", "PUT", "DELETE")) assertTrue(method, NativeOperationPolicy.direct(LEARNING_NODE_PATH, method))
        for (method in listOf("POST", "PATCH", "HEAD", "get", "put", "delete")) assertFalse(method, NativeOperationPolicy.direct(LEARNING_NODE_PATH, method))
        assertTrue(NativeOperationPolicy.direct(LEARNING_RESTORE_PATH, "POST"))
        for (method in listOf("GET", "PUT", "PATCH", "DELETE", "HEAD", "post")) assertFalse(method, NativeOperationPolicy.direct(LEARNING_RESTORE_PATH, method))
        for (path in listOf(
            "$LEARNING_NODE_PATH/extra", "$LEARNING_NODE_PATH/",
            "/api/plugins/beacon/mobile/learning", "/api/plugins/beacon/mobile/learning/extra", "$LEARNING_RESTORE_PATH/extra",
        )) for (method in listOf("GET", "POST", "PUT", "PATCH", "DELETE")) assertFalse("$method $path", NativeOperationPolicy.direct(path, method))
        assertTrue(NativeOperationPolicy.direct("/api/plugins/beacon/mobile/bootstrap", "GET"))
        assertTrue(NativeOperationPolicy.direct("/api/learning/graph", "GET"))

        val getQuery = mapOf("id" to "memory:memory:0:abcdef", "profile" to "default")
        assertTrue(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "GET", null, getQuery))
        assertTrue(NativeOperationPolicy.installBodyAllowed(LEARNING_NODE_PATH, null))
        for (query in listOf(
            mapOf("id" to "deploy"),
            mapOf("profile" to "default"),
            getQuery + ("extra" to "1"),
            mapOf("id" to "bad/id", "profile" to "default"),
            mapOf("id" to "deploy", "profile" to "Bad"),
        )) assertFalse(query.toString(), NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "GET", null, query))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "GET", json("id" to "deploy"), getQuery))

        val edit = learningNodeEditBody("deploy", "content", "default")
        val editExtra = JSONObject(edit.toString()).put("extra", true)
        assertTrue(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "PUT", edit, emptyMap()))
        assertTrue(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "PUT", edit, mapOf("profile" to "default")))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "PUT", edit, mapOf("profile" to "work")))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "PUT", editExtra, emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "PUT", edit, mapOf("extra" to "1")))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "PUT", json("id" to "deploy", "content" to 1, "profile" to "default"), emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "PUT", learningNodeEditBody("deploy", "x".repeat(100_001), "default"), emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "PUT", learningNodeEditBody("bad/id", "content", "default"), emptyMap()))

        val delete = learningNodeDeleteBody("deploy", "default")
        val deleteExtra = JSONObject(delete.toString()).put("extra", true)
        assertTrue(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "DELETE", delete, emptyMap()))
        assertTrue(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "DELETE", delete, mapOf("profile" to "default")))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "DELETE", delete, mapOf("profile" to "work")))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "DELETE", deleteExtra, emptyMap()))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_NODE_PATH, "DELETE", json("id" to "deploy"), emptyMap()))

        val restore = learningSkillRestoreBody("deploy")
        val pluginQuery = mapOf("beacon_profile" to "default")
        assertTrue(NativeOperationPolicy.requestAllowed(LEARNING_RESTORE_PATH, "POST", restore, pluginQuery))
        val restoreCases: List<Pair<JSONObject, Map<String, String>>> = listOf(
            restore to emptyMap(),
            restore to (pluginQuery + ("extra" to "1")),
            json("name" to "deploy", "profile" to "default") to pluginQuery,
            json("name" to "bad/name") to pluginQuery,
            json("name" to "Bad") to pluginQuery,
            json("name" to "x".repeat(65)) to pluginQuery,
            json("name" to "deploy") to mapOf("beacon_profile" to "Bad"),
        )
        for ((body, query) in restoreCases) assertFalse(body.toString() + query, NativeOperationPolicy.requestAllowed(LEARNING_RESTORE_PATH, "POST", body, query))
        assertFalse(NativeOperationPolicy.requestAllowed(LEARNING_RESTORE_PATH, "GET", restore, pluginQuery))
    }

    @Test fun clientRefusesInvalidLearningRequestsBeforeTransport() = runBlocking {
        val requests = AtomicInteger()
        val client = BeaconClient(
            AuthContext("https://learning.synthetic.example", emptyList(), owner = "synthetic-owner", profile = "default", backend = "hermes-dashboard", nativeProvider = "basic"),
            null,
        ) { builder -> builder.addInterceptor { requests.incrementAndGet(); error("Transport must not run") } }
        try {
            assertTrue(runCatching { saveLearningNode(client, "deploy", "default", "x".repeat(100_001)) }.isFailure)
            assertTrue(runCatching { loadLearningNode(client, "bad/id", "default") }.isFailure)
            assertTrue(runCatching { loadLearningNode(client, "deploy", "work") }.isFailure)
            assertTrue(runCatching { deleteLearningNode(client, "../x", "default") }.isFailure)
            assertTrue(runCatching { restoreLearningSkill(client, "bad/name") }.isFailure)
            assertTrue(runCatching { client.nativeRequest("$LEARNING_NODE_PATH/extra") }.isFailure)
            assertTrue(runCatching { client.nativeRequest("/api/plugins/beacon/mobile/learning/extra") }.isFailure)
            assertEquals(0, requests.get())
        } finally {
            client.closeNative()
        }
    }

    @Test fun identicalNotesUseHermesIndexAndAmbiguousStaleIndicesOpenNothing() {
        fun document(target: String, vararg notes: String) = NativeMemoryDocument(target, notes.joinToString("\n\u00a7\n"), "r", true, 8_000)
        val documents = listOf(document("memory", "Same", "Same"), document("user", "Same", "Same"))
        val fingerprint = noteDigest("Same").take(12)
        assertEquals("memory" to 1, askedNote(documents, "memory:memory:1:$fingerprint"))
        assertEquals("user" to 1, askedNote(documents, "memory:profile:3:$fingerprint"))
        assertEquals("memory" to -1, askedNote(documents, "memory:memory:20:$fingerprint"))
        assertEquals("user" to -1, askedNote(documents, "memory:profile:20:$fingerprint"))

        val unique = listOf(document("memory", "First", "Second"), document("user", "Third", "Fourth"))
        assertEquals("memory" to 1, askedNote(unique, "memory:memory:20:" + noteDigest("Second").take(12)))
        assertEquals("user" to 1, askedNote(unique, "memory:profile:23:" + noteDigest("Fourth").take(12)))

        val commented = listOf(document("memory", "<!-- by hand -->\nFirst", "Second"))
        assertEquals("memory" to 0, askedNote(commented, "memory:memory:0:" + noteDigest("<!-- by hand -->\nFirst").take(12)))

        val windows = listOf(document("memory", "First\r\nand its second line", "Second"))
        assertEquals("memory" to 0, askedNote(windows, "memory:memory:0:" + noteDigest("First\nand its second line").take(12)))
    }

    @Test fun constellationKeepsMapsScopedToTheirAccountAndProfile() {
        val sky = LearningSky(tap = 48f)
        val map = LearningSkyMap("owner\u0000profile", sky)
        assertEquals("the completed map stands for its own scope", sky, shownLearningSky(map, "owner\u0000profile"))
        assertNull("another account or profile never reuses the map", shownLearningSky(map, "owner\u0000other"))
    }

    @Test fun touchingAMemoryAskLastsWithTheSavedRoute() {
        val saved = SavedStateHandle()
        val scope = Scope("https://learning.synthetic.example", "synthetic-owner", "default")
        val asked = "memory:memory:13:abcdef"
        rememberLearningOpen(saved, "Memory", asked, scope)
        assertFalse(learningOpenTouched(saved, asked))
        rememberLearningOpenTouched(saved, asked)
        assertTrue(learningOpenTouched(saved, asked))
        assertFalse("a different ask can still scroll", learningOpenTouched(saved, "memory:memory:12:abcdef"))
        clearLearningOpen(saved)
        assertFalse("leaving forgets the touch", learningOpenTouched(saved, asked))
        rememberLearningOpen(saved, "Memory", asked, scope)
        rememberLearningOpenTouched(saved, asked)
        rememberLearningOpen(saved, "Memory", asked, scope)
        assertFalse("opening the star again starts clean", learningOpenTouched(saved, asked))
    }

    /** Row 422: Hermes counts its notes over both documents, so the note is found by its words, not by the number. */
    @Test fun aMemoryStarFindsItsNote() {
        fun document(target: String, vararg notes: String) = NativeMemoryDocument(target, notes.joinToString("\n§\n"), "r", true, 8_000)
        val documents = listOf(document("memory", "Prefers trains", "Waters plants on Sunday"), document("user", "Lives by the harbour", "Reads at night"))
        fun star(source: String, place: Int, words: String) = "memory:$source:$place:${noteDigest(words).take(12)}"
        assertEquals("memory" to 1, askedNote(documents, star("memory", 1, "Waters plants on Sunday")))
        assertEquals("user" to 1, askedNote(documents, star("profile", 3, "Reads at night")))
        assertEquals("changed since: its document, no note", "user" to -1, askedNote(documents, star("profile", 3, "Reads at dawn")))
        assertNull(askedNote(documents, ""))
        assertNull(askedNote(emptyList(), star("memory", 0, "Prefers trains")))
    }
}
