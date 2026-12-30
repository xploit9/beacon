package dev.hermes.android.data

import dev.hermes.android.core.*
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/**
 * A chat on the canonical session authority never receives Hermes' `approval` / `clarify` server requests (those belong to the legacy
 * tui_gateway). Hermes publishes the same questions as events: `approval.request` / `clarify.request` carrying the prompt that
 * gateway/session_pending_controls.py PendingControls.register builds, and `approval.settled` / `clarify.settled` when it ends.
 * Dropping them left every approval invisible while the stream was attached (the any-site card payment waited its 300 s and was declined).
 * The prompt shapes below are exactly PendingControls.register's.
 */
class NativeCanonicalPromptEventsTest {
    @Test fun helperEventsKeepTheirNativeTypeAndFieldsWithoutChangingTheirMappedNames() {
        val events = delivered(2, emit = {
            emitEvent("stored-a", 1, "subagent.start", json("subagent_id" to "helper", "goal" to "Research"))
            emitEvent("stored-a", 2, "subagent.tool", json("subagent_id" to "helper", "tool_name" to "web_search", "tool_count" to 2))
        })
        assertEquals(listOf("background_activity_changed", "native_event"), events.map { it.type })
        assertEquals(listOf("subagent.start", "subagent.tool"), events.map { it.payload().string("event") })
        assertEquals("web_search", events[1].payload().string("tool_name"))
        assertEquals(2, events[1].payload().optInt("tool_count"))
    }
    @Test fun terminalEventsRetainProcessIdentityAndOutput() {
        val events = delivered(2, emit = {
            emitEvent("stored-a", 1, "agent.terminal.output", json("process_id" to "process-a", "chunk" to "Synthetic output"))
            emitEvent("stored-a", 2, "terminal.close", json("process_id" to "process-a"))
        })
        assertEquals(listOf("agent.terminal.output", "terminal.close"), events.map { it.payload().string("event") })
        assertEquals("process-a", events[0].payload().string("process_id"))
        assertEquals("Synthetic output", events[0].payload().string("chunk"))
    }
    private val promptId = "0123456789abcdef0123456789abcdef"
    private val cardCommand = "Fill payment card 'Test card' on http://127.0.0.1:8793"
    private val cardWarning = "The agent wants to enter your saved card details into this checkout page. The card number and CVC never enter the conversation. Approve only if you intend to pay here."

    private fun approvalPrompt(id: String = promptId, command: String = cardCommand, description: String = cardWarning) =
        json("kind" to "approval", "prompt_id" to id, "execution_generation" to 7, "command" to command, "description" to description,
            "choices" to JSONArray().put("once").put("deny"), "timeout_s" to 300)

    private fun clarifyPrompt(id: String = "fedcba9876543210fedcba9876543210") =
        json("kind" to "clarify", "prompt_id" to id, "execution_generation" to 7, "question" to "Which size?",
            "choices" to JSONArray().put("Small").put("Large"), "multi_select" to false)

    private fun settled(id: String) = json("prompt_id" to id, "execution_generation" to 7)

    /** Attach a live stream to a canonical chat, run [emit], and return what the stream delivered once [expected] events arrived. */
    private fun delivered(expected: Int, prepare: NativeOperationsTest.Fixture.() -> Unit = {}, emit: NativeOperationsTest.Fixture.() -> Unit): List<SseEvent> = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply(prepare)
        val events = java.util.concurrent.CopyOnWriteArrayList<SseEvent>()
        val collector = launch(Dispatchers.IO) { f.client.nativeStream("/api/chat/stream", mapOf("session_id" to "stored-a")) { events += it } }
        try {
            withTimeout(5_000) { while (f.calls.count { it.string("method") == "session.events.since" } < 2) delay(10) }
            f.emit()
            withTimeout(5_000) { while (events.size < expected) delay(10) }
            events.toList()
        } finally { collector.cancelAndJoin(); f.client.closeNative() }
    }

    @Test fun aCanonicalApprovalRequestReachesTheChatAsTheApprovalCardWithHermesPromptId() {
        val event = delivered(1, emit = { emitEvent("stored-a", 1, "approval.request", approvalPrompt()) }).single()
        assertEquals("approval", event.type)
        val shown = event.payload()
        assertEquals(promptId, shown.string("approval_id"))
        assertEquals("the chat withdraws a card by this id", promptId, shown.string("id"))
        assertEquals(cardCommand, shown.string("command"))
        assertEquals(cardWarning, shown.string("description"))
        assertEquals(listOf("once", "deny"), shown.getJSONArray("choices").strings())
        assertEquals("stored-a", shown.string("session_id"))
        assertFalse("Hermes sends no surface on this route; only the plugin may add one", shown.has("surface"))
    }

    @Test fun aSurfaceTheRelayAddedIsKeptForTheCardFace() {
        val marked = approvalPrompt().put("surface", "vault-payment")
        val event = delivered(1, emit = { emitEvent("stored-a", 1, "approval.request", marked) }).single()
        assertEquals("approval", event.type)
        assertEquals("vault-payment", event.payload().string("surface"))
    }

    @Test fun aSettledApprovalWithdrawsTheCardByTheSameId() {
        val events = delivered(2, emit = {
            emitEvent("stored-a", 1, "approval.request", approvalPrompt())
            emitEvent("stored-a", 2, "approval.settled", settled(promptId))
        })
        assertEquals(listOf("approval", "request_cancel"), events.map { it.type })
        assertEquals(promptId, events[1].payload().string("id"))
        assertEquals(events[0].payload().string("id"), events[1].payload().string("id"))
    }

    @Test fun aCanonicalClarifyRequestAndItsSettleReachTheChatToo() {
        val clarifyId = "fedcba9876543210fedcba9876543210"
        val events = delivered(2, emit = {
            emitEvent("stored-a", 1, "clarify.request", clarifyPrompt(clarifyId))
            emitEvent("stored-a", 2, "clarify.settled", settled(clarifyId))
        })
        assertEquals(listOf("clarify", "request_cancel"), events.map { it.type })
        assertEquals(clarifyId, events[0].payload().string("clarify_id"))
        assertEquals(clarifyId, events[0].payload().string("id"))
        assertEquals("Which size?", events[0].payload().string("question"))
        assertEquals(clarifyId, events[1].payload().string("id"))
    }

    @Test fun aPromptEventWithoutAnIdIsNotTurnedIntoACard() {
        val events = delivered(2, emit = {
            emitEvent("stored-a", 1, "approval.request", approvalPrompt(id = ""))
            emitEvent("stored-a", 2, "approval.settled", json("execution_generation" to 7))
        })
        assertEquals(listOf("native_event", "native_event"), events.map { it.type })
    }

    @Test fun theCardShownFromTheEventIsAnsweredOnTheSameRequestThroughTheCanonicalRoute() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { prompts = JSONArray().put(approvalPrompt()) }
        val events = java.util.concurrent.CopyOnWriteArrayList<SseEvent>()
        // The chat streams on its own detached connection and answers on the primary one, as the app does.
        val collector = launch(Dispatchers.IO) { f.client.stream("/api/chat/stream", mapOf("session_id" to "stored-a")) { events += it } }
        try {
            withTimeout(5_000) { while (f.calls.count { it.string("method") == "session.events.since" } < 2) delay(10) }
            f.emitEvent("stored-a", 1, "approval.request", approvalPrompt())
            withTimeout(5_000) { while (events.isEmpty()) delay(10) }
            val shown = events.single().payload()
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key, "approval_id" to shown.string("approval_id"), "choice" to "once")
            assertEquals("resolved", f.client.post("/api/approval/respond", body).string("status"))
            val sent = f.calls.single { it.string("method") == "approval.respond" }.getJSONObject("params")
            assertEquals(promptId, sent.string("prompt_id"))
            assertEquals(7, sent.getInt("execution_generation"))
            assertEquals("once", sent.string("choice"))
        } finally { collector.cancelAndJoin(); f.client.closeNative() }
    }

    private val secondId = "11111111111111111111111111111111"

    @Test fun onlyALiveCompletionGetsThePhonesClock() = runBlocking {
        val before = System.currentTimeMillis()
        val live = delivered(1, emit = { emitEvent("stored-a", 1, "message.complete", json("status" to "completed")) }).single()
        assertTrue(live.payload().optLong("_live_completion_ms") in before..System.currentTimeMillis())
        val f = NativeOperationsTest.Fixture(canonical = true)
        var requests = 0
        f.onRpc = { method, _ ->
            if (method != "session.events.since") null else {
                val rows = JSONArray()
                if (++requests > 1) rows.put(json("session_id" to "stored-a", "seq" to 1, "type" to "message.complete", "replay_epoch" to "fixture",
                    "payload" to json("status" to "completed", "_live_completion_ms" to 1234)))
                json("epoch" to "fixture", "latest_seq" to rows.length(), "events" to rows, "open_requests" to JSONArray())
            }
        }
        try {
            val replay = mutableListOf<SseEvent>()
            withTimeout(5_000) { f.client.nativeStream("/api/chat/stream", mapOf("session_id" to "stored-a")) { replay += it } }
            assertFalse(replay.single { it.type == "done" }.payload().has("_live_completion_ms"))
        } finally { f.client.closeNative() }
    }

    /** Row 344: a frame Hermes sends again, and a thought that comes whole after the response, do not say when the model thought. */
    @Test fun onlyAThoughtHeardAsItComesIsTimed() = runBlocking {
        val live = delivered(3, emit = {
            emitEvent("stored-a", 1, "reasoning.delta", json("text" to "A thought"))
            emitEvent("stored-a", 2, "message.delta", json("text" to "Words"))
            emitEvent("stored-a", 3, "reasoning.available", json("text" to "A whole thought"))
        })
        assertEquals(listOf("reasoning" to false, "token" to false, "reasoning" to true), live.map { it.type to it.payload().has(UNTIMED) })
        val f = NativeOperationsTest.Fixture(canonical = true)
        var requests = 0
        f.onRpc = { method, _ ->
            if (method != "session.events.since") null else {
                val rows = JSONArray()
                if (++requests > 1) for ((i, type) in listOf("reasoning.delta", "tool.start", "message.delta", "message.complete").withIndex())
                    rows.put(json("session_id" to "stored-a", "seq" to i + 1, "type" to type, "replay_epoch" to "fixture", "payload" to json("text" to "Missed", "status" to "completed")))
                json("epoch" to "fixture", "latest_seq" to rows.length(), "events" to rows, "open_requests" to JSONArray())
            }
        }
        try {
            val replay = mutableListOf<SseEvent>()
            withTimeout(5_000) { f.client.nativeStream("/api/chat/stream", mapOf("session_id" to "stored-a")) { replay += it } }
            assertEquals("a tool's row is saved, so it carries no mark", listOf("reasoning" to true, "tool" to false, "token" to true, "done" to true), replay.map { it.type to it.payload().has(UNTIMED) })
        } finally { f.client.closeNative() }
    }

    /** Row 494: a message taken back before it started ends with a frame of its own. While another reply runs the stream goes on; with nothing running it ends. */
    @Test fun theEndOfAMessageThatNeverStartedLeavesARunningReplyAlone() = runBlocking {
        for (running in listOf(true, false)) {
            val f = NativeOperationsTest.Fixture(canonical = true).apply { this.running = running }
            var requests = 0
            fun frame(seq: Int, admission: String, payload: JSONObject) = json("session_id" to "stored-a", "seq" to seq, "type" to "message.complete",
                "replay_epoch" to "fixture", "admission_id" to admission, "payload" to payload)
            f.onRpc = { method, _ ->
                if (method != "session.events.since") null else {
                    val rows = JSONArray()
                    if (++requests > 1) rows.put(frame(1, "admission-taken-back", json("text" to "", "admission_id" to "admission-taken-back", "outcome" to "cancelled")))
                        .put(frame(2, "admission-running", json("text" to "Synthetic reply", "status" to "completed")).put("execution_generation", 7))
                    json("epoch" to "fixture", "latest_seq" to rows.length(), "events" to rows, "open_requests" to JSONArray())
                }
            }
            try {
                val seen = mutableListOf<SseEvent>()
                withTimeout(5_000) { f.client.nativeStream("/api/chat/stream", mapOf("session_id" to "stored-a")) { seen += it } }
                assertEquals("running $running", if (running) listOf("native_event", "done") else listOf("done"), seen.map { it.type })
            } finally { f.client.closeNative() }
        }
    }

    @Test fun canonicalQuestionFromTheStreamDoesNotWaitForAnotherSnapshotBeforeItsAnswer() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        val prompt = clarifyPrompt()
        f.prompts = JSONArray().put(prompt)
        try {
            f.client.nativeSession("stored-a")
            val before = f.methods.size
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key,
                "clarify_id" to prompt.string("prompt_id"), "prompt_id" to prompt.string("prompt_id"),
                "execution_generation" to 7, "response" to "Large")
            assertEquals("resolved", f.client.post("/api/clarify/respond", body).string("status"))
            assertEquals(listOf("clarify.respond"), f.methods.drop(before))
        } finally { f.client.closeNative() }
    }

    @Test fun canonicalPollKeepsTheBatchHermesListsAmongOpenServerRequests() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            f.client.nativeSession("stored-a")
            val questions = JSONArray().put(json("qid" to "color", "question" to "Which color?")).put(json("qid" to "size", "question" to "Which size?"))
            val batch = json("id" to "wire-batch", "method" to "clarify", "params" to json("session_id" to "stored-a", "questions" to questions))
            f.onRpc = { method, _ -> if (method != "session.resume") null else json("session_id" to "stored-a", "stored_session_id" to "stored-a",
                "prompts" to JSONArray(), "execution_generation" to 7, "open_requests" to JSONArray().put(batch)) }
            val response = f.client.get("/api/clarify/pending", mapOf("session_id" to "stored-a"))
            assertEquals("wire-batch", response.optJSONObject("pending")?.string("clarify_id"))
            assertEquals(listOf("color", "size"), response.getJSONObject("pending").rows("questions").map { it.string("qid") })
        } finally { f.client.closeNative() }
    }

    @Test fun aFreshLinkAnswersTheExactRequestHermesReplayedWithADifferentWireId() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        val wire = json("id" to "wire-41", "method" to "approval", "params" to json("session_id" to "stored-a",
            "request_id" to "approval-77", "command" to "Synthetic action", "choices" to JSONArray().put("deny")))
        f.openRequests = JSONArray().put(wire)
        try {
            f.client.nativeSession("stored-a")
            f.onRpc = { method, _ -> if (method != "session.resume") null else json("session_id" to "stored-a", "stored_session_id" to "stored-a",
                "prompts" to JSONArray(), "execution_generation" to 7, "open_requests" to f.openRequests) }
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key, "approval_id" to "approval-77", "choice" to "deny")
            val result = f.client.post("/api/approval/respond", body)
            assertTrue("An open request was wrongly reported as ended: $result", result.optBoolean("ok"))
            assertEquals(listOf("wire-41"), f.calls.filter { it.has("result") }.map { it.string("id") })
            assertEquals("deny", f.calls.single { it.has("result") }.getJSONObject("result").getString("choice"))
        } finally { f.client.closeNative() }
    }

    @Test fun anOlderGatewayWhichCannotConfirmOpenRequestsNeverReportsAMissingBatchAsEnded() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            f.client.nativeSession("stored-a")
            f.onRpc = { method, _ -> if (method != "session.resume") null else json("session_id" to "stored-a", "stored_session_id" to "stored-a",
                "prompts" to JSONArray(), "execution_generation" to 7) }
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key,
                "clarify_id" to "missing-wire", "answers" to json("color" to "Amber"))
            assertEquals("unconfirmed", f.client.post("/api/clarify/respond", body).string("status"))
            assertTrue(f.calls.none { it.has("result") || it.string("method") == "clarify.respond" })
        } finally { f.client.closeNative() }
    }

    /** Hermes holds both prompts at once (parallel tool calls): both reach the chat as their own card, Hermes lists the second behind the first, and each is answered on its own id. */
    @Test fun twoApprovalsAtOnceBothReachTheChatAndAreAnsweredEachOnItsOwnPromptId() = runBlocking {
        val second = approvalPrompt(secondId, command = "Run ls")
        val f = NativeOperationsTest.Fixture(canonical = true).apply { prompts = JSONArray().put(approvalPrompt()).put(second) }
        val events = java.util.concurrent.CopyOnWriteArrayList<SseEvent>()
        val collector = launch(Dispatchers.IO) { f.client.stream("/api/chat/stream", mapOf("session_id" to "stored-a")) { events += it } }
        try {
            withTimeout(5_000) { while (f.calls.count { it.string("method") == "session.events.since" } < 2) delay(10) }
            f.emitEvent("stored-a", 1, "approval.request", approvalPrompt())
            f.emitEvent("stored-a", 2, "approval.request", second)
            withTimeout(5_000) { while (events.size < 2) delay(10) }
            assertEquals(listOf("approval", "approval"), events.map { it.type })
            assertEquals(listOf(promptId, secondId), events.map { it.payload().string("approval_id") })
            val pending = f.client.get("/api/approval/pending", mapOf("session_id" to "stored-a"))
            assertEquals(promptId, pending.getJSONObject("pending").string("approval_id"))
            assertEquals(listOf(secondId), pending.rows("waiting").map { it.string("approval_id") })
            for (id in listOf(promptId, secondId)) {
                val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key, "approval_id" to id, "choice" to "once")
                assertEquals(id, f.client.post("/api/approval/respond", body).string("prompt_id"))
            }
            assertEquals(listOf(promptId, secondId), f.calls.filter { it.string("method") == "approval.respond" }.map { it.getJSONObject("params").string("prompt_id") })
        } finally { collector.cancelAndJoin(); f.client.closeNative() }
    }

    @Test fun aClarificationBehindAnotherOneIsListedAsWaiting() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { prompts = JSONArray().put(clarifyPrompt()).put(clarifyPrompt("22222222222222222222222222222222")) }
        try {
            val pending = f.client.get("/api/clarify/pending", mapOf("session_id" to "stored-a"))
            assertEquals("fedcba9876543210fedcba9876543210", pending.getJSONObject("pending").string("clarify_id"))
            assertEquals(listOf("22222222222222222222222222222222"), pending.rows("waiting").map { it.string("clarify_id") })
        } finally { f.client.closeNative() }
    }

    @Test fun anApprovalWithNothingBehindItListsNothingWaiting() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true).apply { prompts = JSONArray().put(approvalPrompt()) }
        try {
            val pending = f.client.get("/api/approval/pending", mapOf("session_id" to "stored-a"))
            assertEquals(promptId, pending.getJSONObject("pending").string("approval_id"))
            assertTrue(pending.rows("waiting").isEmpty())
        } finally { f.client.closeNative() }
    }

    /** Hermes ended the prompt (its own 300 s wait, or it settled while the phone was away) and a snapshot no longer holds it: the tap is answered "ended", not as a lost connection, and sends nothing. */
    @Test fun aTapOnAnApprovalHermesAlreadyEndedSendsNothingAndSaysItEnded() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key, "approval_id" to promptId, "choice" to "once")
            val result = f.client.post("/api/approval/respond", body)
            assertEquals("ended", result.string("status"))
            assertEquals(promptId, result.string("prompt_id"))
            assertTrue(f.calls.none { it.string("method") in setOf("approval.respond", "clarify.respond") })
        } finally { f.client.closeNative() }
    }

    @Test fun aTapOnAQuestionHermesAlreadyEndedSendsNothingAndSaysItEnded() = runBlocking {
        val f = NativeOperationsTest.Fixture(canonical = true)
        try {
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key, "clarify_id" to "fedcba9876543210fedcba9876543210", "response" to "Small")
            val result = f.client.post("/api/clarify/respond", body)
            assertEquals("ended", result.string("status"))
            assertTrue(f.calls.none { it.string("method") in setOf("approval.respond", "clarify.respond") })
        } finally { f.client.closeNative() }
    }

    /** Guard, not part of the fix: without session authority a missing server request may be a dropped socket, so that gateway keeps its own failure. */
    @Test fun aGatewayWithoutSessionAuthorityKeepsItsFailureForARequestItDoesNotHold() = runBlocking {
        val f = NativeOperationsTest.Fixture()
        try {
            val body = json("session_id" to "stored-a", "scope_key" to f.client.scope.session("stored-a").key, "approval_id" to "req-gone", "choice" to "deny")
            val failure = runCatching { f.client.post("/api/approval/respond", body) }.exceptionOrNull()
            assertTrue("expected the server-request failure, got $failure", failure is NativeRequestEnded)
            assertTrue(f.calls.none { it.string("method") in setOf("approval.respond", "clarify.respond") })
        } finally { f.client.closeNative() }
    }
}
