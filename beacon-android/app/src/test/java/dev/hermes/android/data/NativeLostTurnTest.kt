package dev.hermes.android.data

import dev.hermes.android.core.*
import dev.hermes.android.clarifyTypedWords
import dev.hermes.android.restoredAnswerEnded
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * WEDGE-121 (CHATQA-121, 16 Nov 2026): Hermes restarted while a chat's reply ran a terminal tool. Hermes' next run fenced that turn `unknown`
 * (hermes_state_runtime.recover_session_inputs) and holds the chat until its person discards it: nothing queued behind it runs
 * (claim_session_input), Stop has nothing to interrupt and Delete is refused (unknown_execution). Hermes' own clients ask the person
 * (Desktop "Turn lost during restart" Discard, the dashboard chat's Ctrl+X); both call prompt.resolve_unknown. Beacon never did, so the
 * chat sat on "Reply status unknown" with no Stop and Delete said "Stop the reply before deleting this chat."
 *
 * The fixture plays Hermes' rules for that turn: resolve_unknown needs the generation stamped on the lost row and settles it interrupted,
 * then the queue's head starts; cancel retires a queued row.
 */
class NativeLostTurnTest {
    private fun row(id: String, status: String, generation: Long?) = json("admission_id" to id, "status" to status, "outcome" to JSONObject.NULL,
        "execution_generation" to (generation ?: JSONObject.NULL), "authority_epoch" to 125, "sequence" to 1, "input_id" to id, "text" to "synthetic $id",
        "ref" to json("session_id" to "stored-a", "profile_id" to "synthetic-profile"))

    /** A Hermes 1.1.0 prompt restored from the lost generation, with the shape the attach snapshot carries. */
    private fun restoredPrompt(id: String = "q-restored", generation: Long = 8) = json(
        "kind" to "clarify", "prompt_id" to id, "execution_generation" to generation,
        "question" to "Which environment?", "choices" to JSONArray().put("staging").put("prod"),
        "multi_select" to false, "restored" to true, "created_at" to 1.0, "deadline_at" to 9_999_999_999.0, "remaining_s" to 100.0)

    /** A chat whose reply Hermes lost (generation 8, older than the session's current 7 shown at the top), optionally with a message queued behind it. */
    private fun lostChat(follower: Boolean = true, restored: Boolean = false, resolve: (NativeOperationsTest.Fixture, JSONObject) -> JSONObject? = ::hermesResolves) =
        NativeOperationsTest.Fixture(canonical = true).apply {
            running = false
            pending = JSONArray().put(row("lost-1", "unknown", 8))
            if (follower) pending.put(row("next-1", "queued", null))
            if (restored) prompts = JSONArray().put(restoredPrompt())
            onRpc = { method, params ->
                when (method) {
                    "prompt.resolve_unknown" -> resolve(this, params)
                    "prompt.cancel" -> {
                        val rows = pending.objects()
                        val target = rows.firstOrNull { it.string("admission_id") == params.string("admission_id") }
                        if (target == null || target.string("status") != "queued") json("error" to json("code" to 4001, "message" to "stale_generation"))
                        else { pending = JSONArray(rows.filter { it !== target }); target.copy().put("status", "terminal").put("outcome", "cancelled") }
                    }
                    "prompt.receipt" -> pending.objects().firstOrNull { it.string("admission_id") == params.string("admission_id") }?.copy()
                    else -> null
                }
            }
        }

    private fun hermesResolves(f: NativeOperationsTest.Fixture, params: JSONObject): JSONObject {
        val rows = f.pending.objects()
        val lost = rows.firstOrNull { it.string("admission_id") == params.string("admission_id") }
        if (lost == null || lost.string("status") != "unknown" || params.optLong("execution_generation", -1) != lost.optLong("execution_generation"))
            return json("error" to json("code" to 4001, "message" to "stale_generation"))
        val rest = rows.filter { it !== lost }
        // The FIFO behind the lost turn resumes: its head starts at once.
        rest.firstOrNull { it.string("status") == "queued" }?.let { head -> head.put("status", "started").put("execution_generation", 9); f.running = true; f.generation = 9 }
        f.pending = JSONArray(rest)
        return lost.copy().put("status", "terminal").put("outcome", "interrupted")
    }

    private fun NativeOperationsTest.Fixture.sent(method: String) = calls.filter { it.string("method") == method }.map { it.getJSONObject("params") }

    @Test fun desktopQueueHoldIsNotIdleOrRunning() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        fun snapshot(running: Boolean, queued: Boolean, held: Boolean?) = json(
            "session_id" to "stored-a", "stored_session_id" to "stored-a", "running" to running,
            "pending" to JSONArray(if (queued) listOf(row("next-1", "queued", null)) else emptyList()),
            "prompts" to JSONArray(), "info" to json("profile_name" to f.client.scope.profile)
        ).apply { if (held != null) put("queue_held", held) }
        try {
            for ((projection, status) in listOf(
                snapshot(false, true, true) to "held",
                snapshot(false, true, null) to null,
                snapshot(false, true, false) to "queued",
                snapshot(true, true, true) to "working",
                snapshot(false, false, true) to "idle",
            )) {
                f.snapshotOverride = projection
                assertEquals(status, f.client.recoveredNativeSession("stored-a", LostTurnClose.Never)?.second)
            }
            assertTrue(f.sent("prompt.resume_queue").isEmpty())
        } finally { f.client.closeNative() }
    }

    // Follow-up 1 (Root's decision on REVIEW-WEDGE P2-1): a look never releases a message waiting behind the lost turn; the owner's Send does.
    @Test fun aLookLeavesTheLostTurnWhileAMessageWaitsBehindIt() = runBlocking {
        val f = lostChat()
        try {
            assertEquals("lost", f.client.recoveredNativeSession("stored-a")?.second)
            assertFalse(f.methods.contains("prompt.resolve_unknown"))
            assertFalse("The waiting message did not start", f.running)
        } finally { f.client.closeNative() }
    }

    @Test fun aWaitingMessageOnThePhoneAlsoKeepsALookFromClosing() = runBlocking {
        val f = lostChat(follower = false)
        try {
            assertEquals("lost", f.client.recoveredNativeSession("stored-a", LostTurnClose.Never)?.second)
            assertFalse(f.methods.contains("prompt.resolve_unknown"))
        } finally { f.client.closeNative() }
    }

    @Test fun theOwnersSendClosesTheLostTurnAndFollowsTheQueuedMessage() = runBlocking {
        val f = lostChat()
        try {
            val answer = f.client.recoveredNativeSession("stored-a", LostTurnClose.Decided)
            val resolved = f.sent("prompt.resolve_unknown").single()
            assertEquals("stored-a", resolved.string("session_id"))
            assertEquals("lost-1", resolved.string("admission_id"))
            assertEquals("The lost row's own generation, not the session's", 8L, resolved.getLong("execution_generation"))
            assertEquals("The queued message now runs and is followed", "working", answer?.second)
            assertFalse("Nothing is interrupted: nothing ran", f.methods.contains("session.interrupt"))
        } finally { f.client.closeNative() }
    }

    @Test fun withNothingQueuedTheChatIsIdleAgain() = runBlocking {
        val f = lostChat(follower = false)
        try {
            assertEquals("idle", f.client.recoveredNativeSession("stored-a")?.second)
            assertEquals(1, f.sent("prompt.resolve_unknown").size)
        } finally { f.client.closeNative() }
    }

    @Test fun aLostTurnAnotherClientClosedFirstIsReadAgain() = runBlocking {
        // Desktop's Discard won the race: Hermes answers stale_generation and the chat is simply read again.
        val f = lostChat(follower = false) { fixture, _ -> fixture.pending = JSONArray(); json("error" to json("code" to 4001, "message" to "stale_generation")) }
        try {
            assertEquals("idle", f.client.recoveredNativeSession("stored-a")?.second)
            assertEquals("the bind and a look after the refused close", 2, f.sent("session.resume").count { it.optBoolean("omit_messages") })
        } finally { f.client.closeNative() }
    }

    @Test fun aRefusedCloseIsNotReportedAsAnIdleChat() = runBlocking {
        val f = lostChat { _, _ -> json("error" to json("code" to 4001, "message" to "permission_denied")) }
        try {
            assertTrue(runCatching { f.client.recoveredNativeSession("stored-a", LostTurnClose.Decided) }.isFailure)
            assertTrue("Still held: the queued message never ran", f.pending.objects().any { it.string("status") == "unknown" })
        } finally { f.client.closeNative() }
    }

    @Test fun stopClosesALostReply() = runBlocking {
        val f = lostChat(follower = false)
        try {
            val stopped = f.client.get("/api/chat/cancel", mapOf("stream_id" to "stored-a"))
            assertEquals("lost_turn", stopped.string("stopped"))
            assertEquals("lost-1", f.sent("prompt.resolve_unknown").single().string("admission_id"))
            assertFalse(f.methods.contains("session.interrupt"))
            assertTrue(f.pending.objects().isEmpty())
        } finally { f.client.closeNative() }
    }

    @Test fun stopOnARunningReplyStillInterruptsIt() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            f.client.get("/api/chat/cancel", mapOf("stream_id" to "stored-a"))
            assertEquals(7, f.sent("session.interrupt").single().getInt("execution_generation"))
            assertFalse(f.methods.contains("prompt.resolve_unknown"))
        } finally { f.client.closeNative() }
    }

    @Test fun deleteWithdrawsTheWaitingMessageThenClosesTheLostReplyThenDeletes() = runBlocking {
        val f = lostChat()
        try {
            assertEquals("stored-a", f.client.post("/api/session/delete", json("session_id" to "stored-a")).string("deleted"))
            val order = f.methods.filter { it in setOf("prompt.cancel", "prompt.resolve_unknown", "session.mutate") }
            assertEquals("The waiting message goes first, so it never starts when the lost turn closes", listOf("prompt.cancel", "prompt.resolve_unknown", "session.mutate"), order)
            assertEquals("next-1", f.sent("prompt.cancel").single().string("admission_id"))
            assertFalse("The waiting message never ran", f.running)
            assertEquals("delete", f.sent("session.mutate").single().string("operation"))
        } finally { f.client.closeNative() }
    }

    @Test fun deleteStillRefusesAChatThatIsRunning() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { running = true }
        try {
            val failure = runCatching { f.client.post("/api/session/delete", json("session_id" to "stored-a")) }.exceptionOrNull()
            assertEquals("Stop the reply before deleting this chat.", appErrorText(failure!!))
            assertFalse(f.methods.any { it in setOf("session.mutate", "prompt.cancel", "prompt.resolve_unknown") })
        } finally { f.client.closeNative() }
    }

    @Test fun aDeleteHermesRefusesAfterWithdrawingGivesTheWaitingMessageBack() = runBlocking {
        val f = lostChat().apply {
            val hermes = onRpc!!
            onRpc = { method, params -> if (method == "session.mutate") json("error" to json("code" to 4001, "message" to "unknown_execution")) else hermes(method, params) }
        }
        try {
            val failure = runCatching { f.client.post("/api/session/delete", json("session_id" to "stored-a")) }.exceptionOrNull()
            assertEquals(listOf("next-1" to "synthetic next-1"), (failure as DeleteKeptWaiting).withdrawn)
        } finally { f.client.closeNative() }
    }

    @Test fun aReceiptBehindALostReplySaysSo() = runBlocking {
        val f = lostChat()
        try {
            val receipt = NativeOperations(f.client).call("/api/mobile/receipts/next-1", mapOf("session_id" to "stored-a", "admission_id" to "next-1"), "GET", null, 1024 * 1024)
            assertEquals("queued", receipt.string("status"))
            assertTrue(receipt.optBoolean("lost_turn"))
            assertFalse("A receipt is a read: it closes nothing", f.methods.contains("prompt.resolve_unknown"))
        } finally { f.client.closeNative() }
    }

    @Test fun anOrdinaryReceiptCarriesNoLostFlag() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply {
            pending = JSONArray().put(row("next-1", "queued", null))
            onRpc = { method, params -> if (method == "prompt.receipt") pending.objects().first { it.string("admission_id") == params.string("admission_id") }.copy() else null }
        }
        try {
            val receipt = NativeOperations(f.client).call("/api/mobile/receipts/next-1", mapOf("session_id" to "stored-a", "admission_id" to "next-1"), "GET", null, 1024 * 1024)
            assertFalse(receipt.has("lost_turn"))
        } finally { f.client.closeNative() }
    }


    /** steer-129 part 5, F3: a look binds without the messages and reads the chat's status from that same resume, a reopened chat's ([oneRead]) or any other. */
    @Test fun aReopenLookReadsTheStatusFromItsOwnBind() = runBlocking { for (oneRead in listOf(true, false)) {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { running = false; pending = JSONArray() }
        try {
            assertEquals("idle", f.client.recoveredNativeSession("stored-a", oneRead = oneRead)?.second)
            val resumes = f.sent("session.resume")
            assertEquals("one resume (oneRead=$oneRead)", 1, resumes.size)
            assertTrue("without the messages", resumes.single().optBoolean("omit_messages"))
            // Already bound here: the status is read again, never taken from an older bind.
            assertEquals("idle", f.client.recoveredNativeSession("stored-a", oneRead = oneRead)?.second)
            assertEquals("one more resume, never none", 2, f.sent("session.resume").size)
        } finally { f.client.closeNative() }
    } }

    /** steer-129 part 5: a reopen look that closes a lone lost turn still reads the chat again after the close. */
    @Test fun aReopenLookThatClosesALostTurnReadsTheChatAgain() = runBlocking {
        val f = lostChat(follower = false)
        try {
            assertEquals("idle", f.client.recoveredNativeSession("stored-a", oneRead = true)?.second)
            assertEquals(1, f.sent("prompt.resolve_unknown").size)
            assertEquals("the bind, then a fresh read after the close", 2, f.sent("session.resume").size)
        } finally { f.client.closeNative() }
    }

    /** Hermes 1.1.0 restores a clarify question from a lost turn; an automatic look leaves the lost turn for its answer. */
    @Test fun aRestoredQuestionIsLeftForItsAnswerInsteadOfAnAutomaticClose() = runBlocking {
        val f = lostChat(follower = false, restored = true)
        try {
            assertEquals("question", f.client.recoveredNativeSession("stored-a")?.second)
            assertFalse("nothing is discarded before the question is answered", f.methods.contains("prompt.resolve_unknown"))
        } finally { f.client.closeNative() }
    }

    @Test fun onlyAClarifyPromptRestoredFromALostTurnIsOpen() {
        val prompt = restoredPrompt()
        fun snap(vararg rows: JSONObject) = json("prompts" to JSONArray().apply { rows.forEach(::put) })
        assertTrue(restoredQuestionOpen(snap(prompt)))
        assertFalse(restoredQuestionOpen(snap(prompt.copy().put("restored", false))))
        assertFalse(restoredQuestionOpen(snap(prompt.copy().put("kind", "approval"))))
        assertFalse(restoredQuestionOpen(json()))
    }

    @Test fun restoredPromptAppearsInCanonicalPendingQuestionList() = runBlocking {
        val f = lostChat(follower = false, restored = true)
        try {
            val pending = f.client.get("/api/clarify/pending", mapOf("session_id" to "stored-a"))
            assertEquals("q-restored", pending.getJSONObject("pending").string("clarify_id"))
            assertTrue(pending.getJSONObject("pending").opt("restored") == true)
            assertEquals("the restored question counts down from the seconds left", 100.0, pending.getJSONObject("pending").getDouble("timeout_s"), 0.0)
        } finally { f.client.closeNative() }
    }

    @Test fun onlyARestoredPromptWithSecondsLeftGetsItsOwnWait() = runBlocking {
        val plain = restoredPrompt("q-plain", generation = 7).apply { remove("restored"); remove("remaining_s"); remove("deadline_at") }
        val f = lostChat(follower = false, restored = true).apply {
            prompts = JSONArray().put(restoredPrompt("q-short").put("remaining_s", 3.0))
                .put(restoredPrompt("q-open").put("remaining_s", JSONObject.NULL))
                .put(plain)
        }
        try {
            val pending = f.client.get("/api/clarify/pending", mapOf("session_id" to "stored-a"))
            val short = pending.getJSONObject("pending")
            assertEquals("q-short", short.string("clarify_id"))
            assertEquals("the seconds left become the phone's wait", 3.0, short.getDouble("timeout_s"), 0.0)
            val waiting = pending.getJSONArray("waiting")
            assertFalse("a question with no deadline never times out here", waiting.getJSONObject(0).has("timeout_s"))
            assertFalse("a live prompt keeps Hermes' own timeout", waiting.getJSONObject(1).has("timeout_s"))
        } finally { f.client.closeNative() }
    }

    @Test fun stopStillClosesALostTurnHoldingARestoredQuestion() = runBlocking {
        val f = lostChat(follower = false, restored = true)
        try {
            assertEquals("lost_turn", f.client.get("/api/chat/cancel", mapOf("stream_id" to "stored-a")).string("stopped"))
            assertEquals("lost-1", f.sent("prompt.resolve_unknown").single().string("admission_id"))
        } finally { f.client.closeNative() }
    }

    @Test fun deleteStillClosesALostTurnHoldingARestoredQuestion() = runBlocking {
        val f = lostChat(follower = false, restored = true)
        try {
            assertEquals("stored-a", f.client.post("/api/session/delete", json("session_id" to "stored-a")).string("deleted"))
            assertEquals("lost-1", f.sent("prompt.resolve_unknown").single().string("admission_id"))
        } finally { f.client.closeNative() }
    }

    @Test fun anAcceptedRestoredAnswerClosesTheLostTurnOnce() = runBlocking {
        val answered = mutableListOf<JSONObject>()
        val f = lostChat(follower = false, restored = true).apply {
            val base = onRpc!!
            onRpc = { method, params ->
                if (method == "clarify.respond") {
                    answered += params
                    prompts = JSONArray()
                    json("status" to "resolved", "prompt_id" to params.string("prompt_id"))
                } else base(method, params)
            }
        }
        try {
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key,
                "clarify_id" to "q-restored", "prompt_id" to "q-restored", "execution_generation" to 8, "response" to "staging", "_restored" to true)
            val result = f.client.post("/api/clarify/respond", body)
            assertEquals("resolved", result.string("status"))
            assertTrue("the caller refreshes the transcript", result.optBoolean("_lost_closed"))
            val response = answered.single()
            assertEquals("q-restored", response.string("prompt_id"))
            assertEquals(8, response.getInt("execution_generation"))
            assertEquals("staging", response.string("answer"))
            assertEquals("the lost turn closes once", listOf("lost-1"), f.sent("prompt.resolve_unknown").map { it.string("admission_id") })
            assertEquals(1, f.sent("clarify.respond").size)
        } finally { f.client.closeNative() }
    }

    @Test fun aRefusedRestoredAnswerClosesNothing() = runBlocking {
        val f = lostChat(follower = false, restored = true).apply {
            val base = onRpc!!
            onRpc = { method, params ->
                if (method == "clarify.respond") json("error" to json("code" to 4001, "message" to "stale_generation"))
                else base(method, params)
            }
        }
        try {
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key,
                "clarify_id" to "q-restored", "prompt_id" to "q-restored", "execution_generation" to 8, "response" to "staging", "_restored" to true)
            assertTrue(runCatching { f.client.post("/api/clarify/respond", body) }.isFailure)
            assertFalse("a refused answer does not close the lost turn", f.methods.contains("prompt.resolve_unknown"))
        } finally { f.client.closeNative() }
    }

    @Test fun aRestoredAnswerStaysAcceptedWhenClosingFailsAndTheNextOpeningRetries() = runBlocking {
        var refusals = 1
        val f = lostChat(follower = false, restored = true).apply {
            val base = onRpc!!
            onRpc = { method, params ->
                when {
                    method == "clarify.respond" -> {
                        prompts = JSONArray()
                        json("status" to "resolved", "prompt_id" to params.string("prompt_id"))
                    }
                    method == "prompt.resolve_unknown" && refusals-- > 0 -> json("error" to json("code" to 4003, "message" to "permission_denied"))
                    else -> base(method, params)
                }
            }
        }
        try {
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key,
                "clarify_id" to "q-restored", "prompt_id" to "q-restored", "execution_generation" to 8, "response" to "staging", "_restored" to true)
            val answered = f.client.post("/api/clarify/respond", body)
            assertEquals("the accepted answer is not sent again", "resolved", answered.string("status"))
            assertFalse("no refresh until a close succeeds", answered.optBoolean("_lost_closed"))
            assertEquals(1, f.sent("prompt.resolve_unknown").size)
            assertTrue("Hermes still holds the lost turn", f.pending.objects().any { it.string("status") == "unknown" })
            assertEquals("idle", f.client.recoveredNativeSession("stored-a")?.second)
            assertEquals("the next opening retries exactly once", 2, f.sent("prompt.resolve_unknown").size)
            assertEquals("no answer was resent", 1, f.sent("clarify.respond").size)
        } finally { f.client.closeNative() }
    }

    @Test fun aSecondRestoredQuestionKeepsTheLostTurnOpenUntilTheSecondAnswer() = runBlocking {
        val f = lostChat(follower = false, restored = true).apply {
            prompts = JSONArray().put(restoredPrompt("q-first")).put(restoredPrompt("q-second"))
            val base = onRpc!!
            onRpc = { method, params ->
                if (method == "clarify.respond") {
                    prompts = JSONArray(prompts.objects().filter { it.string("prompt_id") != params.string("prompt_id") })
                    json("status" to "resolved", "prompt_id" to params.string("prompt_id"))
                } else base(method, params)
            }
        }
        fun body(id: String) = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key,
            "clarify_id" to id, "prompt_id" to id, "execution_generation" to 8, "response" to "staging", "_restored" to true)
        try {
            val first = f.client.post("/api/clarify/respond", body("q-first"))
            assertEquals("resolved", first.string("status"))
            assertFalse("the second restored question still needs its answer", first.optBoolean("_lost_closed"))
            assertFalse("the lost turn stays open", f.methods.contains("prompt.resolve_unknown"))
            assertEquals("the next question is still listed", "q-second", f.client.get("/api/clarify/pending", mapOf("session_id" to "stored-a")).getJSONObject("pending").string("clarify_id"))
            val second = f.client.post("/api/clarify/respond", body("q-second"))
            assertTrue("the last restored answer closes the lost turn", second.optBoolean("_lost_closed"))
            assertEquals(listOf("lost-1"), f.sent("prompt.resolve_unknown").map { it.string("admission_id") })
            assertEquals(2, f.sent("clarify.respond").size)
        } finally { f.client.closeNative() }
    }

    @Test fun aClarifyAnswerKeepsOnlyTheOwnersTypedWords() {
        val prompt = json("question" to "Where?", "choices" to JSONArray().put("staging").put("prod"))
        assertEquals("", clarifyTypedWords(prompt, json("response" to "staging")))
        assertEquals("Deploy the staging build", clarifyTypedWords(prompt, json("response" to "Deploy the staging build")))
        val batch = json("questions" to JSONArray().put(json("qid" to "env", "choices" to JSONArray().put("staging"))).put(json("qid" to "note")))
        assertEquals("note for the team", clarifyTypedWords(batch, json("answers" to json("env" to "staging", "note" to "note for the team"))))
    }

    @Test fun onlyAStaleRefusalMeansARestoredQuestionIsOver() {
        assertTrue(restoredAnswerEnded(ApiFailure(4001, "stale_generation")))
        assertTrue(restoredAnswerEnded(ApiFailure(4001, "stale_epoch")))
        assertTrue(restoredAnswerEnded(ApiFailure(4001, "Native operation failed", data = json("reason" to "stale_generation"))))
        assertFalse("a 503 leaves the card up", restoredAnswerEnded(ApiFailure(503, "Synthetic unavailable")))
        assertFalse(restoredAnswerEnded(ApiFailure(502, "Bad Gateway")))
        assertFalse(restoredAnswerEnded(java.io.IOException("connection reset")))
        assertFalse(restoredAnswerEnded(IllegalStateException("Couldn't confirm it was sent.")))
    }
}
