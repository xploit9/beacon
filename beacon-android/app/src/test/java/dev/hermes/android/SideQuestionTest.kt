package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.CANONICAL_TICKET_PATH
import dev.hermes.android.data.retainedSideAnswers
import dev.hermes.android.data.runSideQuestion
import dev.hermes.android.data.sendSideQuestion
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking

private fun fixtureTicket(request: Request): Response {
    val missing = request.url.encodedPath == CANONICAL_TICKET_PATH
    val body = if (missing) json("detail" to "Not Found") else json("ticket" to "fixture-ticket")
    return Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (missing) 404 else 200).message("Fixture")
        .body(body.toString().toResponseBody("application/json".toMediaType())).build()
}

/** Row 232: a side question is its own immediate RPC, while its answer uses the kept chat note. */
class SideQuestionTest {
    private fun app() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })

    internal class RpcFixture(private val authority: Boolean, private val btwError: Int? = null, private val ring: List<JSONObject> = emptyList(), private val evictedThrough: Long = 0,
        private val answer: (String) -> JSONObject? = { null }) : WebSocket.Factory {
        val calls = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        val client = BeaconClient(
            AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"),
            null,
            this,
        ) { builder -> builder.addInterceptor { chain -> fixtureTicket(chain.request()) } }

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun cancel() = Unit
                override fun close(code: Int, reason: String?) = true
                override fun send(bytes: ByteString) = false
                override fun send(text: String): Boolean {
                    val frame = JSONObject(text)
                    val method = frame.getString("method")
                    val params = frame.getJSONObject("params")
                    calls += (method to params)
                    if (method == "prompt.btw" && btwError != null) {
                        listener.onMessage(this, json("jsonrpc" to "2.0", "id" to frame.getString("id"),
                            "error" to json("code" to btwError, "message" to "method not found")).toString())
                        return true
                    }
                    val result = when (method) {
                        "session.resume" -> if (authority) json("session_id" to "stored-a", "stored_session_id" to "stored-a", "messages" to JSONArray(), "replay_epoch" to "epoch-1")
                        else json("session_id" to "runtime-a", "session_key" to "stored-a", "messages" to JSONArray())
                        "prompt.btw" -> json("task_id" to "btw_123456")
                        // gateway/session_events.py since(): the shared owner answers only a read that names its epoch; tui_gateway takes no epoch.
                        "session.events.since" -> {
                            val seen = params.getLong("last_seen")
                            val missing = seen < evictedThrough || authority && params.optString("replay_epoch") != "epoch-1"
                            check(authority || !params.has("replay_epoch"))
                            json("epoch" to "epoch-1", "truncated" to missing, "latest_seq" to (ring.lastOrNull()?.getLong("seq") ?: 0L),
                                "events" to JSONArray(if (missing) emptyList() else ring.filter { it.getLong("seq") > seen }))
                        }
                        else -> answer(method) ?: JSONObject()
                    }
                    listener.onMessage(this, json("jsonrpc" to "2.0", "id" to frame.getString("id"), "result" to result).toString())
                    return true
                }
            }
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            listener.onMessage(socket, json("jsonrpc" to "2.0", "method" to "event", "params" to json(
                "type" to "gateway.ready", "payload" to json("session_authority" to authority))).toString())
            return socket
        }
    }

    @Test fun composerHasADedicatedSideQuestionAction() {
        val method = BeaconViewModel::class.java.declaredMethods.firstOrNull { it.name == "askOnSide" }
        assertNotNull("the composer has a dedicated side-question action, not a queue alias", method)
        val root = app()
        val screen = File(root, "src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText()
        assertTrue("the running-turn composer hooks the small local action", screen.contains("AskOnSideButton"))
    }

    @Test fun promptBtwGoesImmediatelyOnTheBoundTurn() = runBlocking {
        for (authority in listOf(false, true)) {
            val fixture = RpcFixture(authority)
            try {
                val binding = fixture.client.nativeSession("stored-a")
                fixture.calls.clear()
                val result = sendSideQuestion(fixture.client, binding.storedSessionId, binding.runtimeSessionId, "why")
                assertEquals("btw_123456", result.string("task_id"))
                assertEquals("only the immediate side-question RPC follows the bound turn", listOf("prompt.btw"), fixture.calls.map { it.first })
                assertEquals(binding.runtimeSessionId, fixture.calls.single().second.string("session_id"))
                assertEquals("why", fixture.calls.single().second.string("text"))
            } finally { fixture.client.closeNative() }
        }
    }

    @Test fun missingPromptBtwKeepsTheDraftAndSendsNothingElse() = runBlocking {
        val fixture = RpcFixture(authority = false, btwError = -32601)
        try {
            val binding = fixture.client.nativeSession("stored-a")
            fixture.calls.clear()
            var accepted = false
            var failure: Throwable? = null
            runSideQuestion(
                send = { sendSideQuestion(fixture.client, binding.storedSessionId, binding.runtimeSessionId, "why") },
                failed = { failure = it },
                accepted = { accepted = true },
            )
            assertFalse("the refusal cannot settle the draft as accepted", accepted)
            assertEquals("the failure reaches the localized error path", -32601, (failure as? ApiFailure)?.status)
            assertEquals("no command fallback, queue or parent send follows", listOf("prompt.btw"), fixture.calls.map { it.first })

            val root = app()
            val vm = File(root, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
            assertTrue("the failure path shows the short localized error", vm.contains("notice(dev.hermes.android.push.serviceText(app, \"side question failed — draft kept\"))"))
            val catalog = JSONObject(File(root, "src/main/assets/native-locales.json").readText())
            val locales = catalog.keys().asSequence().toList()
            assertEquals(16, locales.size)
            for (locale in locales) assertTrue(locale, catalog.getJSONObject(locale).optString("side question failed — draft kept").isNotBlank())
        } finally { fixture.client.closeNative() }
    }

    @Test fun answerSurvivesTheKeptChatNoteCache() {
        val note = requireNotNull(eventNote("btw_complete", json("message" to "synthetic side answer", "question" to "why", "task_id" to "task-1"), 1_700_000_000_020L))
        val restored = decodeLearningNotes(encodeLearningNotes(listOf(note))).single()
        assertEquals("the answer note survives the same cache encoding used on reopen", note, restored)
        assertEquals("why" to "synthetic side answer", sideAnswer(restored))
    }

    /** Hermes keeps a side answer only in the chat's event ring; with session authority a read names the ring's epoch, without it the answer does. */
    @Test fun theAnswerIsReadFromTheChatsOwnRing() = runBlocking {
        val ring = listOf(
            json("seq" to 8, "type" to "message.complete", "payload" to json("text" to "Synthetic reply")),
            json("seq" to 9, "type" to "btw.complete", "payload" to json("task_id" to "btw_123456", "question" to "why", "text" to "synthetic side answer")),
        )
        for (authority in listOf(false, true)) for (evictedThrough in listOf(0L, 8L)) {
            val fixture = RpcFixture(authority, ring = ring, evictedThrough = evictedThrough)
            try {
                val found = requireNotNull(fixture.client.retainedSideAnswers("stored-a")).single()
                assertEquals("btw_123456", found.string("task_id"))
                val answer = requireNotNull(eventNote("btw_complete", found, 1_700_000_000_020L))
                val receipt = requireNotNull(receiptNote("btw", "btw_123456", "why", 1_700_000_000_000L))
                assertEquals("the found answer takes its receipt's row", "why" to "synthetic side answer", sideAnswer(mergeLearningNotes(listOf(receipt), listOf(answer)).single()))
                assertEquals("nothing is sent again", emptyList<String>(), fixture.calls.map { it.first }.filter { it.startsWith("prompt.") })
            } finally { fixture.client.closeNative() }
        }
    }

    @Test fun aRingWithoutTheAnswerIsReadAsEmpty() = runBlocking {
        val fixture = RpcFixture(authority = true)
        try { assertEquals(emptyList<JSONObject>(), fixture.client.retainedSideAnswers("stored-a")) } finally { fixture.client.closeNative() }
    }

    @Test fun aWaitingSideQuestionIsSavedAndNeverReplacesItsAnswer() {
        val receipt = requireNotNull(receiptNote("btw", "btw_123456", "why", 1_700_000_000_000L))
        val restored = decodeLearningNotes(encodeLearningNotes(listOf(receipt))).single()
        assertTrue("a restart finds the question still waiting", isWaitingReceipt(restored))
        val answer = requireNotNull(eventNote("btw_complete", json("text" to "synthetic side answer", "question" to "why", "task_id" to "btw_123456"), 1_700_000_000_020L))
        val refusal = requireNotNull(eventNote("btw_complete", json("text" to "error: synthetic refusal", "question" to "why", "task_id" to "btw_123456"), 1_700_000_000_020L))
        for (first in listOf(answer, refusal))
            assertEquals("Hermes can answer before the phone draws the receipt", first, mergeLearningNotes(listOf(first), listOf(receipt)).single())
        val ended = endedReceipt(receipt)
        assertFalse(isWaitingReceipt(ended))
        assertEquals("why", sideAnswer(ended).first)
        assertEquals("a look that found nothing never replaces the answer", answer, mergeLearningNotes(listOf(answer), listOf(ended)).single())
        assertEquals("a late answer still replaces the ended card", answer, mergeLearningNotes(listOf(ended), listOf(answer)).single())
        // After ten minutes the card says that no answer came, and is still looked for.
        val late = receipt.copy(detail = json("task_id" to "btw_123456", "question" to "why", "pending" to true, "failed" to true))
        assertTrue(isWaitingReceipt(late))
        assertEquals("the answer takes its place", answer, mergeLearningNotes(listOf(late), listOf(answer)).single())
        assertEquals("a card the owner put away stays away", "dismissed", noteDecision(mergeLearningNotes(listOf(putAwayNote(late)), listOf(answer)).single()))
    }
}
