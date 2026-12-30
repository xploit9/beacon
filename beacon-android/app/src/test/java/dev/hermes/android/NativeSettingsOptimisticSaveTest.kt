package dev.hermes.android

import androidx.lifecycle.SavedStateHandle
import dev.hermes.android.data.AuthContext
import dev.hermes.android.core.json
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The two settings saves show their new value on the tap's own frame: the notes and the instructions are what the page draws while
 * Hermes answers. A refusal puts the old content, the editor and the draft back, with the existing error text.
 */
class NativeSettingsOptimisticSaveTest {
    private class MemoryServer(private val refuse: Boolean) {
        @Volatile var content = "Old notes"
        @Volatile var seen: String? = null
        val gate = CountDownLatch(1)
        private fun document(value: String, revision: String) = json("target" to "memory", "content" to value, "revision" to revision, "enabled" to true, "limit" to 2000)

        fun client() = BeaconClient(AuthContext("https://perf-b-memory.example", emptyList(), owner = "owner", profile = "work"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val (code, body) = when {
                    request.url.encodedPath == "/api/memory" -> 200 to """{"active":"builtin"}"""
                    request.url.encodedPath.endsWith("/memory/documents") && request.method == "PUT" -> {
                        val input = Buffer().also { request.body?.writeTo(it) }.readUtf8().let(::JSONObject)
                        seen = input.getString("content")
                        check(gate.await(5, TimeUnit.SECONDS)) { "the test never released the answer" }
                        if (refuse) 500 to """{"detail":"Hermes is busy"}"""
                        else { content = input.getString("content"); 200 to json("ok" to true, "document" to document(content, "b".repeat(64))).toString() }
                    }
                    request.url.encodedPath.endsWith("/memory/documents") -> 200 to json("documents" to JSONArray().put(document(content, "a".repeat(64)))).toString()
                    else -> 404 to "{}"
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture").body(body.toResponseBody("application/json".toMediaType())).build()
            }
        }
    }

    private fun memoryScenario(refuse: Boolean, verify: (NativePhoneSettings, MemoryServer) -> Unit) = runBlocking {
        val server = MemoryServer(refuse)
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
            editor.loadMemory(); worker.coroutineContext[Job]!!.children.toList().joinAll()
            assertEquals("Old notes", editor.memory.value.documents.single().content)
            editor.editMemory("memory"); editor.memoryDraft("New notes"); editor.saveMemory()
            // The note the page draws while the request runs is the draft; the editor is closed and the thin bar says it is saving.
            assertEquals("New notes", editor.memory.value.documents.single().content)
            assertEquals("", editor.memory.value.editing)
            assertTrue("the save is visibly in flight", editor.memory.value.saving)
            server.gate.countDown()
            worker.coroutineContext[Job]!!.children.toList().joinAll()
            verify(editor, server)
        } finally { worker.cancel(); client.closeNative() }
    }

    @Test(timeout = 15_000) fun aMemorySaveShowsTheNewNoteAtTheTapAndHermesConfirmsIt() = memoryScenario(false) { editor, server ->
        assertEquals("New notes", server.seen)
        val state = editor.memory.value
        assertEquals("New notes", state.documents.single().content)
        assertEquals("b".repeat(64), state.documents.single().revision)
        assertEquals("", state.editing); assertEquals("", state.draft); assertFalse(state.saving)
        // 433: the editor shows the saved notes; nothing above it repeats that.
        assertEquals("", state.message); assertEquals("", state.error)
    }

    @Test(timeout = 15_000) fun aRefusedMemorySavePutsTheOldNoteAndDraftBack() = memoryScenario(true) { editor, _ ->
        val state = editor.memory.value
        assertEquals("Old notes", state.documents.single().content)
        assertEquals("memory", state.editing); assertEquals("New notes", state.draft)
        assertFalse(state.saving); assertTrue(state.error.isNotBlank()); assertEquals("", state.message)
    }

    @Test(timeout = 15_000) fun emptyMemoryVisitKeepsItsBaseline() = runBlocking {
        val server = MemoryServer(false)
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
            editor.memorySeen("memory", emptySet())
            assertTrue("an empty visit is a known baseline", editor.memory.value.seen.containsKey("memory"))
            assertEquals(emptySet<String>(), editor.memory.value.seen["memory"])
        } finally { worker.cancel(); client.closeNative() }
    }

    private class SkillsServer(private val refuse: Boolean, private val receiptIncludesDocument: Boolean) {
        @Volatile var content = "Original instructions"
        @Volatile var revision = "a".repeat(64)
        @Volatile var seen: String? = null
        @Volatile var readBacks = 0
        val gate = CountDownLatch(1)
        private val skill = json("name" to "mail", "description" to "Read mail", "category" to "work", "enabled" to false, "essential" to false, "requirements" to JSONArray())

        fun client() = BeaconClient(AuthContext("https://perf-b-skills.example", emptyList(), owner = "owner", profile = "work"), null) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val (code, body) = when {
                    request.url.encodedPath == "/api/plugins/beacon/mobile/skills" -> 200 to json("items" to JSONArray().put(skill), "warnings" to JSONArray()).toString()
                    request.url.encodedPath.endsWith("/skills/content") && request.method == "PUT" -> {
                        val input = Buffer().also { request.body?.writeTo(it) }.readUtf8().let(::JSONObject)
                        seen = input.getString("content")
                        check(gate.await(5, TimeUnit.SECONDS)) { "the test never released the answer" }
                        if (refuse) 500 to """{"detail":"Hermes is busy"}"""
                        else {
                            content = input.getString("content")
                            revision = "b".repeat(64)
                            val receipt = json("success" to true)
                            if (receiptIncludesDocument) receipt.put("document", json("name" to "mail", "content" to content, "revision" to revision))
                            200 to receipt.toString()
                        }
                    }
                    request.url.encodedPath.endsWith("/skills/content") -> {
                        if (seen != null) readBacks++
                        if (receiptIncludesDocument && seen != null) {
                            500 to """{"detail":"The follow-up read is unavailable"}"""
                        } else {
                            200 to json("name" to "mail", "content" to content, "revision" to revision).toString()
                        }
                    }
                    else -> 404 to "{}"
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture").body(body.toResponseBody("application/json".toMediaType())).build()
            }
        }
    }

    private fun skillsScenario(refuse: Boolean, receiptIncludesDocument: Boolean = false, verify: (NativePhoneSettings, SkillsServer) -> Unit) = runBlocking {
        val server = SkillsServer(refuse, receiptIncludesDocument)
        val client = server.client()
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val editor = NativePhoneSettings(worker, SavedStateHandle()) { client }
            editor.loadSkills(); worker.coroutineContext[Job]!!.children.toList().joinAll()
            editor.openSkill(editor.skills.value.skills.single()); worker.coroutineContext[Job]!!.children.toList().joinAll()
            editor.skillEdit(true); editor.skillDraft("New instructions"); editor.saveSkill()
            // The instructions the page draws while the request runs are the draft, with the editor closed.
            assertEquals("New instructions", editor.skills.value.content?.content)
            assertFalse(editor.skills.value.editing); assertTrue("the save is visibly in flight", editor.skills.value.saving)
            server.gate.countDown()
            worker.coroutineContext[Job]!!.children.toList().joinAll()
            verify(editor, server)
        } finally { worker.cancel(); client.closeNative() }
    }

    @Test(timeout = 15_000) fun aSkillSaveShowsTheNewInstructionsAtTheTapAndHermesConfirmsThem() = skillsScenario(false) { editor, server ->
        assertEquals("New instructions", server.seen)
        val state = editor.skills.value
        assertEquals("New instructions", state.content?.content)
        assertEquals("b".repeat(64), state.content?.revision)
        assertFalse(state.editing); assertFalse(state.saving); assertEquals("", state.draft)
        // 433: the editor shows the saved instructions; the list behind it no longer adds a line above it.
        assertEquals("", state.notice); assertEquals(null, state.error)
    }

    @Test(timeout = 15_000) fun aRefusedSkillSavePutsTheEditorAndDraftBack() = skillsScenario(true) { editor, _ ->
        val state = editor.skills.value
        assertEquals("Original instructions", state.content?.content)
        assertEquals("a".repeat(64), state.content?.revision)
        assertTrue(state.editing); assertEquals("New instructions", state.draft)
        assertFalse(state.saving); assertNotNull(state.error); assertEquals(null, state.notice)
        println("PERF_B_SETTINGS_SAVES_OK")
    }

    @Test(timeout = 15_000) fun aSkillSaveSettlesFromTheWrittenDocumentWithoutASecondRead() = skillsScenario(
        refuse = false, receiptIncludesDocument = true,
    ) { editor, server ->
        val state = editor.skills.value
        assertEquals("New instructions", state.content?.content)
        assertEquals("b".repeat(64), state.content?.revision)
        assertEquals(0, server.readBacks)
        assertFalse(state.saving)
        assertFalse(state.editing)
        assertEquals("", state.notice) // 433: no saved line above the editor
    }

    @Test(timeout = 15_000) fun aSkillSaveWithAnOlderPluginReadsBackTheMissingDocumentOnce() = skillsScenario(
        refuse = false, receiptIncludesDocument = false,
    ) { editor, server ->
        val state = editor.skills.value
        assertEquals(1, server.readBacks)
        assertEquals("b".repeat(64), state.content?.revision)
        assertEquals("", state.notice) // 433: no saved line above the editor
    }
}
