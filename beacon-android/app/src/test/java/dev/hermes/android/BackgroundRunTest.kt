package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.CANONICAL_TICKET_PATH
import dev.hermes.android.data.runSideQuestion
import dev.hermes.android.data.sendBackgroundRun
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

/** Row 232: a background run uses its own immediate RPC and a kept chat note. */
class BackgroundRunTest {
    private fun app() = requireNotNull(listOf(".", "app", "beacon-android/app").map(::File).firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })

    private class RpcFixture(private val authority: Boolean, private val rpcError: Int? = null, private val missingTask: Boolean = false) : WebSocket.Factory {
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
                    if (method == "prompt.background" && rpcError != null) {
                        listener.onMessage(this, json("jsonrpc" to "2.0", "id" to frame.getString("id"),
                            "error" to json("code" to rpcError, "message" to "method not found")).toString())
                        return true
                    }
                    val result = when (method) {
                        "session.resume" -> if (authority) json("session_id" to "stored-a", "stored_session_id" to "stored-a", "messages" to JSONArray())
                        else json("session_id" to "runtime-a", "session_key" to "stored-a", "messages" to JSONArray())
                        "prompt.background" -> if (missingTask) JSONObject() else json("task_id" to "btw_123456")
                        else -> JSONObject()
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

    @Test fun composerHasADedicatedBackgroundAction() {
        val method = BeaconViewModel::class.java.declaredMethods.firstOrNull { it.name == "runInBackground" }
        assertNotNull("the composer has a dedicated background action, not a queue alias", method)
        val root = app()
        val screen = File(root, "src/main/java/dev/hermes/android/ui/ChatScreen.kt").readText()
        assertTrue("the running-turn composer hooks the small local action", screen.contains("BackgroundRunMenu"))
    }

    @Test fun promptBackgroundGoesImmediatelyOnTheBoundTurn() = runBlocking {
        for (authority in listOf(false, true)) {
            val fixture = RpcFixture(authority)
            try {
                val binding = fixture.client.nativeSession("stored-a")
                fixture.calls.clear()
                val result = sendBackgroundRun(fixture.client, binding.storedSessionId, binding.runtimeSessionId, "why")
                assertEquals("btw_123456", result.string("task_id"))
                assertEquals("only the immediate background RPC follows the bound turn", listOf("prompt.background"), fixture.calls.map { it.first })
                assertEquals(binding.runtimeSessionId, fixture.calls.single().second.string("session_id"))
                assertEquals("why", fixture.calls.single().second.string("text"))
            } finally { fixture.client.closeNative() }
        }
    }

    @Test fun missingPromptBackgroundKeepsTheDraftAndSendsNothingElse() = runBlocking {
        val fixture = RpcFixture(authority = false, rpcError = -32601)
        try {
            val binding = fixture.client.nativeSession("stored-a")
            fixture.calls.clear()
            var accepted = false
            var failure: Throwable? = null
            runSideQuestion(
                send = { sendBackgroundRun(fixture.client, binding.storedSessionId, binding.runtimeSessionId, "why") },
                failed = { failure = it },
                accepted = { accepted = true },
            )
            assertFalse("the refusal cannot settle the draft as accepted", accepted)
            assertEquals("the failure reaches the localized error path", -32601, (failure as? ApiFailure)?.status)
            assertEquals("no command fallback, queue or parent send follows", listOf("prompt.background"), fixture.calls.map { it.first })

            val root = app()
            val vm = File(root, "src/main/java/dev/hermes/android/BeaconViewModel.kt").readText()
            assertTrue("the failure path shows the short localized error", vm.contains("notice(dev.hermes.android.push.serviceText(app, \"background run failed — draft kept\"))"))
            val catalog = JSONObject(File(root, "src/main/assets/native-locales.json").readText())
            val locales = catalog.keys().asSequence().toList()
            assertEquals(16, locales.size)
            for (locale in locales) {
                assertTrue(locale, catalog.getJSONObject(locale).optString("background run failed — draft kept").isNotBlank())
                assertTrue(locale, catalog.getJSONObject(locale).optString("run in background").isNotBlank())
            }
        } finally { fixture.client.closeNative() }
    }

    @Test fun responseWithoutTaskIdKeepsDraft() = runBlocking {
        val fixture = RpcFixture(authority = false, missingTask = true)
        try {
            val binding = fixture.client.nativeSession("stored-a")
            fixture.calls.clear()
            var accepted = false
            var failed = false
            runSideQuestion(
                send = { sendBackgroundRun(fixture.client, binding.storedSessionId, binding.runtimeSessionId, "why") },
                failed = { failed = true },
                accepted = { accepted = true },
            )
            assertTrue(failed)
            assertFalse(accepted)
            assertEquals(listOf("prompt.background"), fixture.calls.map { it.first })
        } finally { fixture.client.closeNative() }
    }

    @Test fun answerSurvivesTheKeptChatNoteCache() {
        val root = app()
        val native = File(root, "src/main/java/dev/hermes/android/data/NativeOperations.kt").readText()
        assertTrue(native.contains("\"background.complete\" -> if (payload.string(\"text\").isBlank())"))
        assertTrue(native.contains("payload.put(\"message\", payload.string(\"text\")); \"background_complete\""))
        val note = requireNotNull(eventNote("background_complete", json("message" to "synthetic background answer", "task_id" to "task-1"), 1_700_000_000_020L))
        val restored = decodeLearningNotes(encodeLearningNotes(listOf(note))).single()
        assertEquals("the answer note survives the same cache encoding used on reopen", note, restored)
        assertEquals("" to "synthetic background answer", sideAnswer(restored))
    }

    @Test fun backgroundReceiptSurvivesCacheAndIsReplacedByTheAnswer() {
        val receipt = requireNotNull(receiptNote("background", "bg_123456", "summarise my inbox", 1_700_000_000_000L))
        val cached = decodeLearningNotes(encodeLearningNotes(listOf(receipt))).single()
        assertEquals("the receipt task id survives the saved note cache", "bg_123456", cached.detail.string("task_id"))
        val answer = requireNotNull(eventNote("background_complete",
            json("message" to "synthetic background answer", "task_id" to "bg_123456"), 1_700_000_000_020L))
        assertEquals("the answer joins the receipt by its stable task id", "background:bg_123456", answer.id)
        assertEquals("task_id", "bg_123456", answer.detail.string("task_id"))
        val completed = mergeLearningNotes(listOf(cached), listOf(answer))
        assertEquals("one completion replaces the receipt", 1, completed.size)
        assertEquals("synthetic background answer", completed.single().text)
        assertEquals("the completed note survives the same cache", completed.single(), decodeLearningNotes(encodeLearningNotes(completed)).single())
        val late = mergeLearningNotes(listOf(answer), listOf(receipt))
        assertEquals("a delayed receipt never replaces the answer", "synthetic background answer", late.single().text)
    }

    /**
     * The receipt is the owner's words plus a pending flag, never an English line the app has to read back.
     * A translated menu item used to save "Running in background: ..." in English, and an answer starting with the same words read as still running.
     */
    @Test fun aReceiptKeepsTheQuestionAndItsPendingStateNotAnEnglishPrefix() {
        val receipt = requireNotNull(receiptNote("background", "bg_123456", "summarise my inbox", 1_700_000_000_000L))
        assertEquals("background:bg_123456", receipt.id)
        assertEquals("the heading is the words the owner asked", "summarise my inbox", receipt.detail.string("question"))
        assertTrue("the receipt says it is still running", receipt.detail.optBoolean("pending"))
        assertEquals("the words are kept once, not as a prefix", "summarise my inbox", receipt.text)
        assertTrue("a pending receipt is still a receipt", isWaitingReceipt(receipt))
        assertEquals("the heading is the words the owner asked", "summarise my inbox", sideAnswer(receipt).first)
        val restored = decodeLearningNotes(encodeLearningNotes(listOf(receipt))).single()
        assertTrue("a pending receipt is restored from the cold cache", isWaitingReceipt(restored))
        assertEquals("summarise my inbox", sideAnswer(restored).first)

        val answer = requireNotNull(eventNote("background_complete",
            json("message" to "Running in background: three plans", "question" to "how many plans", "task_id" to "bg_123456"), 9L))
        assertFalse("an answer that reads like the old receipt is never still running", isWaitingReceipt(answer))
        assertEquals("how many plans" to "Running in background: three plans", sideAnswer(answer))
    }

    /** A task Hermes closed with nothing to show is said shortly, keeps its heading and can be put away. */
    @Test fun aClosedBackgroundTaskWithoutAnAnswerSaysSoAndKeepsItsHeading() {
        val receipt = requireNotNull(receiptNote("background", "bg_654321", "summarise my inbox", 1_700_000_000_000L))
        val closed = endedReceipt(receipt)
        assertTrue("a closed task says so", closed.detail.optBoolean("failed"))
        assertFalse("a closed task is no longer running", isWaitingReceipt(closed))
        assertEquals("summarise my inbox", closed.detail.string("question"))
        assertEquals("the heading keeps the owner's words", "summarise my inbox", sideAnswer(closed).first)
        val answer = requireNotNull(eventNote("background_complete",
            json("message" to "synthetic late answer", "task_id" to "bg_654321"), 1_700_000_000_020L))
        assertEquals("a late answer still replaces the closed card", "synthetic late answer",
            mergeLearningNotes(listOf(closed), listOf(answer)).single().text)
        val refused = requireNotNull(eventNote("background_complete", json("text" to "error: synthetic refusal", "task_id" to "bg_654321"), 1_700_000_000_001L))
        assertEquals("a run that fails before its receipt is drawn keeps the owner's words", "summarise my inbox",
            mergeLearningNotes(listOf(refused), listOf(receipt)).single().detail.string("question"))
        assertEquals("a look that found nothing never replaces an answer that arrived meanwhile", "synthetic late answer",
            mergeLearningNotes(listOf(answer), listOf(closed)).single().text)
    }

    /**
     * A side answer is the answer, not a learning line. It keeps far more than 500 characters, live and
     * after the cache, and one that is still too long ends with an ellipsis so no words vanish unannounced.
     */
    @Test fun aSideAnswerKeepsItsWordsAndACutOneSaysSo() {
        val long = "Synthetic background answer. ".repeat(200).trim()
        val kept = requireNotNull(chatNote("background:bg_123456", long, 1_700_000_000_000L, "background"))
        assertEquals("a background answer keeps 4000 characters", 4000, kept.text.length)
        assertTrue("a cut answer ends visibly", kept.text.endsWith("\u2026"))
        val restored = decodeLearningNotes(encodeLearningNotes(listOf(kept))).single()
        assertEquals("the cut answer survives the cache as it was drawn", kept.text, restored.text)
        val short = "Synthetic background answer."
        assertEquals("an answer under the limit keeps every word and gets no marker", short,
            requireNotNull(chatNote("background:bg_1", short, 5L, "background")).text)
        assertEquals("a learning line keeps its own 500", 500, requireNotNull(chatNote("learning:1", long, 5L, "memory")).text.length)
        val btw = requireNotNull(chatNote("btw:1", long, 5L, "btw"))
        assertEquals("a side question's answer keeps the same room", 4000, btw.text.length)
    }

    /**
     * A receipt the owner put away is saved with that decision, so the late answer Hermes emits for the same task draws no line
     * — live, through the cache, or after a restart — while another task's answer still arrives.
     */
    @Test fun aFrameForAReceiptTheOwnerPutAwayDrawsNoLine() {
        val receipt = requireNotNull(receiptNote("background", "bg_232000", "summarise my inbox", 1_700_000_000_000L))
        val putAway = putAwayNote(receipt)
        assertFalse("a put-away receipt no longer says it runs", putAway.detail.optBoolean("pending"))
        assertEquals("the decision is saved with the row", "dismissed", noteDecision(putAway))
        val restored = decodeLearningNotes(encodeLearningNotes(listOf(putAway))).single()
        assertEquals("a restart finds the decision in the saved copy", "dismissed", noteDecision(restored))
        assertEquals("the heading survives being put away", "summarise my inbox", putAway.detail.string("question"))
        val answer = requireNotNull(eventNote("background_complete",
            json("text" to "Three synthetic plans, one clear choice.", "task_id" to "bg_232000"), 1_700_000_000_020L))
        assertEquals("the put-away receipt's own late answer draws nothing", listOf(restored), mergeLearningNotes(listOf(restored), listOf(answer)))
        val other = requireNotNull(eventNote("background_complete",
            json("text" to "Another synthetic answer", "task_id" to "bg_232001"), 1_700_000_000_030L))
        assertEquals("another task's answer still arrives", listOf(restored, other), mergeLearningNotes(listOf(restored), listOf(other)))
    }

    /**
     * Hermes' live background frame carries no question of its own, so the answer it brings keeps the heading the receipt
     * already showed instead of arriving empty.
     */
    @Test fun aLiveAnswerWithoutAQuestionKeepsTheReceiptsHeading() {
        // The receipt as it is saved, so this case also runs against the app that had no rule for it.
        val receipt = LearningNote("background:bg_232002", "summarise my inbox", 1_700_000_000_000L, "background",
            json("task_id" to "bg_232002", "question" to "summarise my inbox", "pending" to true))
        val live = requireNotNull(eventNote("background_complete",
            json("text" to "Three synthetic plans, one clear choice.", "task_id" to "bg_232002"), 1_700_000_000_020L))
        assertEquals("Hermes' own live frame carries no question", "", live.detail.string("question"))
        val answered = mergeLearningNotes(listOf(receipt), listOf(live)).single()
        assertFalse("the answer replaces the receipt", answered.detail.optBoolean("pending"))
        assertEquals("summarise my inbox" to "Three synthetic plans, one clear choice.", sideAnswer(answered))
        assertEquals("the kept heading survives the cache", "summarise my inbox",
            sideAnswer(decodeLearningNotes(encodeLearningNotes(listOf(answered))).single()).first)
    }

    @Test fun theBackgroundStatesAreWordedInEveryShippedLanguage() {
        val root = app()
        val catalog = JSONObject(File(root, "src/main/assets/native-locales.json").readText(Charsets.UTF_8))
        val locales = catalog.keys().asSequence().toList()
        assertEquals(16, locales.size)
        for (locale in locales) {
            val strings = catalog.getJSONObject(locale)
            assertTrue("$locale is missing the running state", strings.optString("running in background...").isNotBlank())
            assertTrue("$locale is missing the side question's running state", strings.optString("running").isNotBlank())
            assertTrue("$locale is missing the closed state", strings.optString("no answer came back").isNotBlank())
            assertTrue("$locale is missing the dismiss action", strings.optString("dismiss").isNotBlank())
        }
    }

    @Test fun acceptedBackgroundRunReportsTheTaskForItsReceipt() = runBlocking {
        var task = ""
        runSideQuestion({ json("task_id" to "bg_123456") }, { throw it }) {
            task = it.string("task_id")
        }
        assertEquals("the accepted RPC names the receipt task", "bg_123456", task)

        var acceptedOnFailure = false
        var failure: Throwable? = null
        runSideQuestion({ error("fixture refusal") }, { failure = it }) {
            acceptedOnFailure = true
        }
        assertNotNull(failure)
        assertFalse("a refused request never draws a receipt", acceptedOnFailure)
    }

    @Test fun backgroundAnswerRecoveryUsesTheStoredAssistantRow() {
        val receipt = requireNotNull(receiptNote("background", "bg_123456", "summarise my inbox", 1_700_000_000_000L))
        assertEquals("background:bg_123456", receipt.id)
        assertEquals("summarise my inbox", receipt.text)
        assertTrue(isWaitingReceipt(receipt))
        assertEquals("bg_123456", receipt.detail.string("task_id"))
        val restoredReceipt = decodeLearningNotes(encodeLearningNotes(listOf(receipt))).single()
        assertTrue("a pending receipt is restored from the cold cache", isWaitingReceipt(restoredReceipt))

        val page = json(
            "session_id" to "bg_123456",
            "profile" to "default",
            "messages" to JSONArray()
                .put(json("role" to "user", "content" to "summarise my inbox", "timestamp" to 1_700_000_000.000))
                .put(json("role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(json("id" to "call-1")),
                    "timestamp" to 1_700_000_000.010))
                .put(json("role" to "assistant", "display_content" to "synthetic background answer",
                    "content" to "model-only text", "timestamp" to 1_700_000_000.020))
                .put(json("role" to "assistant", "display_kind" to "hidden", "content" to "hidden scaffold",
                    "timestamp" to 1_700_000_000.030)),
        )
        val recovered = requireNotNull(backgroundAnswerNote(page, "bg_123456", "default", 99L))
        assertEquals("background:bg_123456", recovered.id)
        assertEquals("synthetic background answer", recovered.text)
        assertEquals("bg_123456", recovered.detail.string("task_id"))
        assertEquals("the Hermes row timestamp is milliseconds", 1_700_000_000_020L, recovered.at)
        val answered = mergeLearningNotes(listOf(restoredReceipt), listOf(recovered)).single()
        assertEquals("the recovered answer replaces the restored receipt once", recovered.id, answered.id)
        assertEquals("an answer keeps the question the owner asked", "summarise my inbox", answered.detail.string("question"))
        assertFalse("a recovered answer is no longer pending", isWaitingReceipt(answered))

        val empty = json("session_id" to "bg_123456", "profile" to "default", "messages" to JSONArray()
            .put(json("role" to "assistant", "content" to "", "tool_calls" to JSONArray().put(json("id" to "call-1")))))
        assertEquals(null, backgroundAnswerNote(empty, "bg_123456", "default", 99L))
        assertEquals("another profile is not this task", null, backgroundAnswerNote(page, "bg_123456", "other", 99L))
        assertEquals("another session is not this task", null, backgroundAnswerNote(page, "bg_999999", "default", 99L))
    }
}
