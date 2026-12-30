package dev.hermes.android.voice

import dev.hermes.android.core.json
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/** Contract v3 with Hermes in reach: what the live model is answered, frame by frame, and the words and audio of its replies. */
class CallToolFlowV3AnswersTest : CallToolFlowV3Base() {
    @Test(timeout = 15000) fun aDeclaredToolIsOneRequestAndItsResultTheFunctionsOnlyAnswer() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.model("f-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("f-1").isNotEmpty() }
            delay(300)
            val sent = call.hermes.bodies("/tools/invoke").single()
            assertEquals("notes_search", sent.getString("tool"));assertEquals(8000, sent.getInt("wait_ms"))
            assertEquals(call.requestId("f-1"), sent.getString("request_id"));assertEquals("groceries", sent.getJSONObject("arguments").getString("query"))
            assertFalse("A v3 invoke never carries a v2 tool_id", sent.has("tool_id"))
            assertTrue("No tool search first", call.hermes.paths().none { it.endsWith("/tools") })
            val invoke = call.hermes.requests.first { it.first.requestUrl!!.encodedPath.endsWith("/tools/invoke") }.first
            assertEquals("3", invoke.getHeader("X-Beacon-Call-Contract"))
            val told = call.told("f-1").single()
            assertEquals("completed", told.getString("status"));assertFalse(told.getBoolean("will_update"))
            assertEquals("Synthetic groceries", told.getJSONObject("result").getJSONArray("notes").getJSONObject(0).getString("title"))
            assertTrue("The tool window shows the result", call.events.any { it.optString("type") == "tool_receipt" && it.optString("status") == "completed" })
        } finally { call.close() }
    }

    @Test(timeout = 14000) fun aFinalNativeUncertaintySettlesTheModelOnce() = runBlocking {
        val call = Call(v3())
        val reads = java.util.concurrent.atomic.AtomicInteger()
        try {
            // Matches gateway_tools.receipt_v3 for a dispatched mutation with an unknown outcome.
            fun terminal(id: String) = json("request_id" to id, "tool_id" to fixture("invoke_running").getString("tool_id"),
                "tool_name" to "notes_search", "tool" to "notes_search", "read_only" to false,
                "status" to "uncertain", "ran_on_hermes" to true, "error_code" to "outcome_unknown",
                "reason" to "Tool outcome unavailable", "server_ms" to JSONObject())
            call.hermes.invoke = { body, _ -> call.hermes.ok(terminal(body.getString("request_id"))) }
            call.hermes.status = { id -> reads.incrementAndGet(); terminal(id) }
            call.start()
            call.model("server-unknown", "notes_search", json("query" to "fixture"))
            call.until { call.told("server-unknown").any { it.optString("status") == "uncertain" } }
            delay(2200)
            val requestId = call.requestId("server-unknown")
            val duplicate = terminal(requestId).put("type", "receipt").put("seq", 1)
            call.hermes.pages.put(json("call_id" to "call", "events" to JSONArray().put(duplicate), "next_after" to 1, "closed" to false))
            delay(400)
            val final = call.told("server-unknown").count { !it.getBoolean("will_update") }
            assertEquals(0, reads.get())
            assertEquals(1, call.hermes.bodies("/tools/invoke").size)
            assertEquals("An authoritative native terminal outcome must settle the function", 1, final)
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun aToolStillRunningIsAStateAndItsLateResultComesOnceOverTheUpdates() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
            call.start()
            call.model("f-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("f-1").isNotEmpty() }
            val running = call.told("f-1").single()
            // A running answer within 8 s of the call is quiet progress (on a real v3 plugin it comes only after its 8 s wait).
            assertEquals("running", running.getString("status"));assertTrue(running.getBoolean("will_update"));assertEquals(true, running.get("ran_on_hermes"))
            assertEquals("SILENT", call.responses("f-1").single().getString("scheduling"))
            val page = fixture("updates_page")
            val completed = page.getJSONArray("events").getJSONObject(2).put("request_id", call.requestId("f-1"))
            val delivery = JSONObject(page.toString()).put("events", JSONArray().put(completed)).put("closed", false)
            // At least once: the same page arrives twice, and the reset snapshot carries it a third time.
            call.hermes.pages += delivery;call.hermes.pages += delivery
            call.hermes.pages += JSONObject(fixture("updates_reset").toString()).put("events", JSONArray().put(JSONObject(completed.toString()))).put("closed", false)
            call.until { call.told("f-1").size >= 2 }
            call.until { call.hermes.pages.isEmpty() }
            delay(500)
            assertEquals(listOf("running", "completed"), call.told("f-1").map { it.getString("status") })
            assertFalse(call.told("f-1").last().getBoolean("will_update"))
            assertEquals("Still one invoke: the result came by itself", 1, call.hermes.bodies("/tools/invoke").size)
            assertTrue(call.hermes.paths().any { it.endsWith("/calls/call/updates") })
        } finally { call.close() }
    }

    // REVIEW-INT-121 finding 3, 1.2.0 plugin: a tool is quiet while it has just started, still_running once after 8 s, then its result.
    @Test(timeout = 25000) fun onA120PluginAToolIsQuietUntilTheNoticeThenStillRunningOnce() = runBlocking {
        val call = Call(v2())
        try {
            val started = System.currentTimeMillis()
            call.hermes.invoke = { body, _ -> call.hermes.ok(JSONObject().put("request_id", body.getString("request_id")).put("tool_id", "b".repeat(64)).put("tool_name", "notes_search").put("status", "running")) }
            call.hermes.status = { id -> JSONObject().put("request_id", id).put("tool_id", "b".repeat(64)).put("tool_name", "notes_search")
                .apply { if (System.currentTimeMillis() - started < 10_000) put("status", "running") else put("status", "completed").put("result", JSONObject().put("ok", true)) } }
            call.start()
            call.model("v-2", "invoke_tool", json("tool_id" to "b".repeat(64), "arguments" to "{\"query\":\"groceries\"}"))
            call.until { call.responses("v-2").isNotEmpty() }
            assertEquals("running", call.told("v-2").first().getString("status"));assertEquals("SILENT", call.responses("v-2").first().getString("scheduling"))
            call.until(15_000) { call.told("v-2").size >= 3 }
            assertEquals(listOf("running", "still_running", "completed"), call.told("v-2").map { it.getString("status") })
            assertEquals("WHEN_IDLE", call.responses("v-2")[1].getString("scheduling"))
            // Device round 3: the owner hears it is going on at the notice, once (a later "running" from Hermes is the same state).
            assertTrue("still_running at the notice (CALL_NOTICE_MS, 3 s)", call.told("v-2")[1].getLong("elapsed_ms") in 3_000L until CALL_INVOKE_WAIT_MS)
        } finally { call.close() }
    }

    // REVIEW-INT-121 finding 5: a setup the provider refuses because of the profile's own tools is tried once more without them.
    @Test(timeout = 15000) fun aSetupRefusedWithTheProfilesToolsIsTriedOnceWithoutThem() = runBlocking {
        val call = Call(v3())
        try {
            call.refuseDeclaringSetups = 1
            call.start()
            val setups = call.frames.filter { it.has("setup") }
            assertEquals(2, setups.size)
            assertTrue(setups[0].toString().contains("\"notes_search\""))
            val second = setups[1].toString()
            assertFalse("the second setup declares none of the profile's tools", second.contains("\"notes_search\""))
            assertTrue("they stay reachable", second.contains("\"discover_tools\"") && second.contains(CallInstruction.DISCOVER.trim()))
            assertTrue("the call goes on", call.events.any { it.optString("state") == "listening" })
            assertTrue(call.events.none { it.optString("type") == "error" })
            // REVIEW-INT-121-2 finding 3: the stage log of the retry says how many of the profile's tools it left out.
            val stages = call.events.filter { it.optString("type") == "media_diagnostic" && it.optString("stage") == "provider_setup_sent" }
            assertEquals(v3().getJSONArray("tool_declarations").length(), stages.last().optInt("declarations_dropped"))
        } finally { call.close() }
    }

    // REVIEW-INT-121 finding 13: tools the setup leaves out are counted in the phone's stage log (the fault suite reads it).
    @Test(timeout = 15000) fun theDeclarationsASetupLeavesOutAreCountedInTheStageLog() = runBlocking {
        val context = v3().apply { getJSONArray("tool_declarations").put(JSONObject().put("name", "bad.name").put("description", "Synthetic.")
            .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject())).put("read_only", true).put("tool_id", "e".repeat(64))) }
        val call = Call(context)
        try {
            call.start()
            val sent = call.events.first { it.optString("type") == "media_diagnostic" && it.optString("stage") == "provider_setup_sent" }
            assertEquals(1, sent.getInt("declarations_dropped"))
        } finally { call.close() }
    }

    // REVIEW-INT-121-2 finding 5: a function of a replaced provider session is told only its final result, as data; a state is not
    // said there as an "outcome".
    @Test(timeout = 15000) fun aStateForAFunctionOfAReplacedSessionIsNotSaidAsAnOutcome() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
            call.start()
            call.model("f-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("f-1").isNotEmpty() }
            // The provider session is replaced (a Gemini session without a resumption handle starts afresh).
            val (first, listener) = call.firstSession()
            listener.onClosing(first, 1000, "Synthetic reconnect")
            call.until(6000) { call.frames.count { it.has("setup") } >= 2 }
            val replaced = call.frames.size
            // The link is lost: the waiting function's lost_result now belongs to a session that never saw it. Hermes is out of reach until
            // the loss is told (past LINK_STATE_SETTLE_MS). Follow-up 16: losing only the updates polls no longer loses the link for long, as
            // the lost link's probe finds Hermes answering other requests (device round 4, F1).
            call.hermes.down = true
            call.until(10_000) { call.events.any { it.optString("type") == "hermes_link" && !it.getBoolean("reachable") } }
            call.hermes.down = false
            // Hermes answers again and the result comes; that final result is said to the new session as data.
            val completed = fixture("updates_page").getJSONArray("events").getJSONObject(2).put("request_id", call.requestId("f-1"))
            call.hermes.pages += JSONObject(fixture("updates_page").toString()).put("events", JSONArray().put(completed)).put("closed", false)
            call.until(6000) { call.frames.drop(replaced).any { it.toString().contains("Verified earlier notes_search tool outcome") } }
            delay(300)
            val outcomes = call.frames.drop(replaced).map { it.toString() }.filter { it.contains("Verified earlier notes_search tool outcome") }
            assertTrue("a state went to the new session as an outcome: $outcomes", outcomes.none { it.contains("lost_result") })
            assertEquals("only the final result", 1, outcomes.size);assertTrue(outcomes.single().contains("completed"))
        } finally { call.close() }
    }

    // Device round 3 (F3): a ready result waits for a slow call the model is also waiting on, but only until the notice (CALL_NOTICE_MS):
    // then it goes in the same tool response as the slow call's "still running", one answer from the model, and the slow result later.
    // (Replaces REVIEW-E4 P2-1's 1 s settle, which split a frame of Hermes reads into a turn per result.)
    @Test(timeout = 20000) fun aReadyResultWaitsForASlowCallOnlyUntilTheNoticeAndGoesWithIt() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                if (body.optString("tool") == "session_search") Thread.sleep(5_000)
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            val (socket, listener) = call.sessions.last()
            val asked = System.currentTimeMillis()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "fast", "name" to "notes_search", "args" to json("query" to "groceries")))
                .put(json("id" to "slow", "name" to "session_search", "args" to json("query" to "invoices"))))).toString())
            call.until(5000) { call.responses("fast").isNotEmpty() }
            val at = System.currentTimeMillis() - asked
            assertTrue("held until the notice: $at ms", at in 2_800..4_500)
            val release = call.toolResponses().single { rows -> rows.any { it.getString("id") == "fast" } }
            assertEquals(setOf("fast", "slow"), release.map { it.getString("id") }.toSet())
            assertEquals("one answer for both", listOf("SILENT", "WHEN_IDLE"), release.map { it.getString("scheduling") })
            assertEquals("still_running", release.single { it.getString("id") == "slow" }.getJSONObject("response").getString("status"))
            call.until(10_000) { call.told("slow").size >= 2 }
            assertEquals("completed", call.told("slow").last().getString("status"))
            assertEquals("one answer per release", 2, call.prompts().size)
        } finally { call.close() }
    }

    // REVIEW-E4 P2-1: three fast reads in one frame still make one spoken turn: two quietly, then the last spoken.
    @Test(timeout = 15000) fun threeFastReadsInOneFrameMakeOneTurn() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                if (body.optString("tool") == "session_search") Thread.sleep(300)
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            val (socket, listener) = call.sessions.last()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "r-a", "name" to "notes_search", "args" to json("query" to "groceries")))
                .put(json("id" to "r-b", "name" to "session_search", "args" to json("query" to "invoices")))
                .put(json("id" to "r-c", "name" to "notes_search", "args" to json("query" to "receipts"))))).toString())
            call.until(4000) { listOf("r-a", "r-b", "r-c").all { call.responses(it).isNotEmpty() } }
            val finals = listOf("r-a", "r-b", "r-c").map { call.responses(it).single() }
            assertEquals(1, finals.count { it.getString("scheduling") == "WHEN_IDLE" })
            assertEquals(2, finals.count { it.getString("scheduling") == "SILENT" })
        } finally { call.close() }
    }

    // REVIEW-E4 P3-2: a transient close of a resumed setup tries the handle once more (the model keeps its context); refused again, a new
    // session starts.
    @Test(timeout = 25000) fun aTransientCloseOfAResumedSessionTriesTheHandleOnceMore() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.server(json("sessionResumptionUpdate" to json("newHandle" to "synthetic-handle-1", "resumable" to true)))
            call.refuseResumedCode = 1011
            call.refuseResumedSetups = 2
            val (socket, listener) = call.sessions.last()
            listener.onClosing(socket, 1001, "Going away")
            call.until(12_000) { call.frames.count { it.has("setup") } >= 4 && call.sessions.size >= 2 }
            val setups = call.frames.filter { it.has("setup") }.map { it.getJSONObject("setup").optJSONObject("sessionResumption")?.optString("handle").orEmpty() }
            assertEquals(listOf("", "synthetic-handle-1", "synthetic-handle-1", ""), setups.take(4))
            assertTrue(call.failures.toString(), call.failures.isEmpty())
        } finally { call.close() }
    }

    /** The model's own audio, [n] in every byte. */
    private fun chunk(n: Int) = json("modelTurn" to json("parts" to JSONArray().put(json("inlineData" to json("mimeType" to "audio/pcm;rate=24000",
        "data" to java.util.Base64.getEncoder().encodeToString(ByteArray(480) { n.toByte() }))))))

    /** Row 497: a call rang and was refused in the middle of an answer, and what still came of the answer was spoken from there. */
    @Test(timeout = 15000) fun aReplyThatMetAHoldStaysSilentToItsEnd() = runBlocking {
        val held = java.util.concurrent.atomic.AtomicBoolean()
        val call = Call(v3(), held = held::get)
        fun hold(value: Boolean) { held.set(value); call.voice.microphoneModeChanged() }
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.content(chunk(1)); hold(true); call.content(chunk(2)); hold(false); call.content(chunk(3))
            call.content(json("outputTranscription" to json("text" to "The whole answer.")))
            call.content(json("turnComplete" to true))
            call.content(chunk(4)); hold(true); hold(false); call.content(chunk(5))
            call.content(json("interrupted" to true))
            call.content(chunk(6)); hold(true); hold(false); call.content(chunk(7))
            call.model("lookup", "notes_search", json("query" to "x"))
            call.content(chunk(8))
            assertEquals("The next reply is heard, and what follows a tool too", listOf(1, 4, 6, 8), call.audio.map { it[0].toInt() })
            assertTrue("Its words stay on the page", call.events.any { it.optString("text") == "The whole answer." })
        } finally { call.close() }
    }

    // REVIEW-E4 P2-2 at the call: a sentence that starts like one of an earlier turn has its audio held while it matches, then played in
    // order with the rest; its caption comes whole.
    @Test(timeout = 15000) fun aNewSentenceThatStartsLikeAnEarlierOneLosesNoAudio() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.content(json("outputTranscription" to json("text" to "You have a meeting at 9.")));call.content(chunk(1))
            call.content(json("turnComplete" to true))
            call.content(json("outputTranscription" to json("text" to "You have a meeting")));call.content(chunk(2))
            call.content(json("outputTranscription" to json("text" to " at")));call.content(chunk(3))
            call.content(json("outputTranscription" to json("text" to " 2.")));call.content(chunk(4))
            call.content(json("turnComplete" to true))
            delay(200)
            assertEquals(listOf(1, 2, 3, 4), call.audio.map { it[0].toInt() })
            val said = call.events.filter { it.optString("type") == "transcript" && it.optString("role") == "assistant" }.joinToString("") { it.optString("text") }
            assertEquals("You have a meeting at 9.You have a meeting at 2.", said)
        } finally { call.close() }
    }

    // REVIEW-E4 P3-3: the debug frame log keeps the non-audio frames only.
    @Test(timeout = 15000) fun theFrameLogKeepsNoAudioFrames() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            val before = call.voice.frameLog().size
            call.content(json("modelTurn" to json("parts" to JSONArray().put(json("inlineData" to json("mimeType" to "audio/pcm;rate=24000",
                "data" to java.util.Base64.getEncoder().encodeToString(ByteArray(480))))))))
            call.content(json("outputTranscription" to json("text" to "Hello.")))
            val added = call.voice.frameLog().drop(before)
            assertEquals(1, added.size);assertEquals("Hello.", added.single().getString("said"))
        } finally { call.close() }
    }

    // Device round 2, item 1: every muted call ended after ~8 minutes. The provider closed each connection for client inactivity; after the
    // fourth resume it no longer had the session, and each retry of the same handle was refused until the call dropped. A refused resume
    // now starts a new session from the conversation so far.
    @Test(timeout = 25000) fun aResumedSessionTheProviderNoLongerHasStartsAFreshOne() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.server(json("sessionResumptionUpdate" to json("newHandle" to "synthetic-handle-1", "resumable" to true)))
            call.refuseResumedSetups = 10
            val (socket, listener) = call.sessions.last()
            listener.onClosing(socket, 1008, "Session closed due to client inactivity.")
            call.until(10_000) { call.frames.count { it.has("setup") } >= 3 && call.sessions.size >= 2 }
            val setups = call.frames.filter { it.has("setup") }.map { it.getJSONObject("setup").optJSONObject("sessionResumption")?.optString("handle").orEmpty() }
            assertEquals("synthetic-handle-1", setups[1])
            assertEquals("the next one is a new session", "", setups[2])
            delay(1_000)
            assertTrue(call.failures.toString(), call.failures.isEmpty())
            assertTrue(call.events.any { it.optString("stage") == "provider_error" && it.optBoolean("resume_refused") })
        } finally { call.close() }
    }

    // Device round 2, item 1: Gemini ends a connection after ~2 minutes without a client message, and a muted microphone sends none. A short
    // silence goes out when the client has sent nothing for a while (never microphone data).
    @Test(timeout = 15000) fun whileTheClientSendsNothingAShortSilenceKeepsTheConnection() = runBlocking {
        val call = Call(v3())
        try {
            call.voice.keepAliveMs = 600
            call.start()
            call.until(6000) { call.frames.any { it.optJSONObject("realtimeInput")?.optJSONObject("audio") != null } }
            val audio = call.frames.mapNotNull { it.optJSONObject("realtimeInput")?.optJSONObject("audio") }.first()
            assertTrue(java.util.Base64.getDecoder().decode(audio.getString("data")).all { it == 0.toByte() })
        } finally { call.close() }
    }

    // Device round 2, item 3: the model's notes ("*   **Analysis:** ...") came in its transcript. Speech never carries markdown bold: such a
    // piece is left out of the captions and the chat; its words around it stay.
    @Test(timeout = 15000) fun theModelsNotesNeverReachTheCaptions() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.content(json("outputTranscription" to json("text" to "Hermes is on it. ")))
            call.content(json("outputTranscription" to json("text" to "The chat will have it.  *   **Analysis:** The user is asking to search past conversations.")))
            call.content(json("outputTranscription" to json("text" to "---\n\nIn the meantime,")))
            call.content(json("turnComplete" to true))
            delay(200)
            val said = call.events.filter { it.optString("type") == "transcript" && it.optString("role") == "assistant" }.joinToString("") { it.optString("text") }
            // REVIEW-E4 P3-5: the words before the mark in the same piece stay.
            assertEquals("Hermes is on it. The chat will have it.", said)
        } finally { call.close() }
    }

    // Device round 2, item 3: Gemini Live starts a turn for every spoken response; one frame of reads drew a turn per result and the answer
    // was said again. A result goes quietly (SILENT, the function closed) while another function of the same frame is still open; the last
    // one is spoken, with the others already in the model's context.
    @Test(timeout = 15000) fun aFrameOfReadsIsAnsweredWithOneSpokenTurn() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                if (body.optString("tool") == "session_search") Thread.sleep(800)
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            val (socket, listener) = call.firstSession()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "r-a", "name" to "notes_search", "args" to json("query" to "groceries")))
                .put(json("id" to "r-b", "name" to "session_search", "args" to json("query" to "invoices"))))).toString())
            call.until { call.responses("r-a").isNotEmpty() && call.responses("r-b").isNotEmpty() }
            // One release (device round 3): both results in one tool response, the last asks for the answer. Which call opened first, and so
            // comes first in the release, is up to the two calls' own coroutines.
            val release = call.toolResponses().single { rows -> rows.any { it.getString("id") == "r-a" } }
            assertEquals(setOf("r-a", "r-b"), release.map { it.getString("id") }.toSet())
            assertEquals(listOf("SILENT", "WHEN_IDLE"), release.map { it.getString("scheduling") })
            assertTrue(release.all { !it.getBoolean("willContinue") && it.getJSONObject("response").getString("status") == "completed" })
        } finally { call.close() }
    }

    // Device round 2, item 3: the model asked for a search again while the first was still running; that answer started a turn of its own.
    @Test(timeout = 15000) fun aRequestAskedAgainWhileTheFirstRunsIsAnsweredQuietly() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
            call.start()
            call.model("r-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("r-1").isNotEmpty() }
            call.model("r-2", "notes_search", json("query" to "groceries"))
            call.until { call.responses("r-2").isNotEmpty() }
            val again = call.responses("r-2").single()
            assertEquals("already_requested", again.getJSONObject("response").getString("status"))
            assertEquals("SILENT", again.getString("scheduling"));assertFalse(again.getBoolean("willContinue"))
        } finally { call.close() }
    }

    // Device round 2, item 3: the delay run said its result twice word for word, the second time in the turn of a following spoken answer.
    // The restored RepeatGuard holds a sentence said again before the owner speaks (its audio and its caption).
    @Test(timeout = 15000) fun aSentenceSaidAgainBeforeTheOwnerSpeaksIsHeldBack() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            val line = "I searched your past conversations, but I couldn't find any mentions of invoices."
            call.content(json("outputTranscription" to json("text" to line)));call.content(json("turnComplete" to true))
            call.content(json("outputTranscription" to json("text" to line)));call.content(json("turnComplete" to true))
            delay(200)
            val said = call.events.filter { it.optString("type") == "transcript" && it.optString("role") == "assistant" }.map { it.optString("text") }.filter(String::isNotBlank)
            assertEquals(listOf(line), said)
        } finally { call.close() }
    }

    // REVIEW-E3-2 finding 2 (the reviewer's proof E, inverted): a write and the same read in one frame: the read goes to Hermes, after the
    // frame dropped the reusable reads.
    @Test(timeout = 15000) fun aWriteAndTheSameReadInOneFrameAskHermesForTheRead() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                val write = body.optString("tool") == "t_hermes_notes_create"
                if (write) Thread.sleep(600)
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")).apply { if (write) put("read_only", false).put("tool", "t_hermes_notes_create").put("tool_name", "t_hermes_notes_create") })
            }
            call.start()
            call.model("r-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("r-1").isNotEmpty() }
            val (socket, listener) = call.firstSession()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "w-1", "name" to "t_hermes_notes_create", "args" to json("title" to "Synthetic groceries note")))
                .put(json("id" to "r-2", "name" to "notes_search", "args" to json("query" to "groceries"))))).toString())
            call.until { call.told("r-2").isNotEmpty() && call.told("w-1").isNotEmpty() }
            assertFalse(call.told("r-2").single().optBoolean("repeated_request"))
            assertEquals(3, call.hermes.bodies("/tools/invoke").size)
        } finally { call.close() }
    }

    // REVIEW-E3 finding 2 (the reviewer's proof C, inverted): a read after a write in the same call goes to Hermes again.
    @Test(timeout = 15000) fun aReadAfterAWriteIsAskedOfHermesAgain() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                val write = body.optString("tool") == "t_hermes_notes_create"
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")).apply { if (write) put("read_only", false).put("tool", "t_hermes_notes_create").put("tool_name", "t_hermes_notes_create") })
            }
            call.start()
            call.model("r-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("r-1").isNotEmpty() }
            call.model("w-1", "t_hermes_notes_create", json("title" to "Synthetic groceries note"))
            call.until { call.told("w-1").isNotEmpty() }
            call.model("r-2", "notes_search", json("query" to "groceries"))
            call.until { call.told("r-2").isNotEmpty() }
            assertEquals("the second read reached Hermes", 3, call.hermes.bodies("/tools/invoke").size)
            assertFalse(call.told("r-2").single().optBoolean("repeated_request"))
        } finally { call.close() }
    }

    // REVIEW-E3 finding 2: the reuse covers a repeat moments later only (10 s), not a "check again" a while after.
    @Test(timeout = 25000) fun aReadRepeatedAfterTenSecondsIsAskedOfHermesAgain() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.model("r-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("r-1").isNotEmpty() }
            delay(10_300)
            call.model("r-2", "notes_search", json("query" to "groceries"))
            call.until { call.told("r-2").isNotEmpty() }
            assertEquals(2, call.hermes.bodies("/tools/invoke").size)
        } finally { call.close() }
    }

    // Device round 1, item 7: a function call refused on the phone before it reached Hermes says what was wrong, to the model and in the
    // call's tool log, so the model can fix it in one retry and the log shows why.
    @Test(timeout = 15000) fun aRefusedArgumentNamesItsProblem() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.model("m-1", "hermes_memory", JSONObject())
            call.until { call.told("m-1").isNotEmpty() }
            val told = call.told("m-1").single()
            assertEquals("invalid_arguments", told.getString("detail"))
            assertEquals("hermes_memory takes exactly one argument, query", told.getString("problem"))
            assertEquals("invalid_arguments", call.events.last { it.optString("type") == "tool_receipt" && it.optString("request_id") == call.requestId("m-1") }.getString("detail"))
        } finally { call.close() }
    }

    // Device round 1, item 8: the model asked for the same search 3 s after its result and a second card waited for nobody. A read this
    // call completed with the same arguments moments ago is answered with that result.
    @Test(timeout = 15000) fun theSameReadAskedAgainMomentsLaterIsAnsweredWithItsResult() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.model("f-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("f-1").isNotEmpty() }
            call.model("f-3", "notes_search", json("query" to "groceries"))
            call.until { call.told("f-3").isNotEmpty() }
            assertEquals("one request to Hermes", 1, call.hermes.bodies("/tools/invoke").size)
            val again = call.told("f-3").single()
            assertEquals("completed", again.getString("status"));assertTrue(again.getBoolean("repeated_request"))
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun aProviderSendingTheSameCallAgainNeverRunsItTwice() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.model("f-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("f-1").isNotEmpty() }
            call.model("f-1", "notes_search", json("query" to "groceries"))
            delay(500)
            assertEquals(1, call.hermes.bodies("/tools/invoke").size)
            assertEquals("Nothing follows a final result for the same call", 1, call.told("f-1").size)
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun anOpenCallSentAgainIsNotToldItsStateTwice() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
            call.start()
            call.model("r-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("r-1").isNotEmpty() }
            call.model("r-1", "notes_search", json("query" to "groceries"))
            delay(500)
            assertEquals(1, call.hermes.bodies("/tools/invoke").size)
            assertEquals("The same state is never sent twice in a row (contract section 6)", 1, call.told("r-1").size)
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun aToolNotDeclaredOrABadArgumentNeverReachesHermes() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.model("x-1", "delete_everything", json())
            call.model("x-2", "invoke_tool", json("tool_id" to "notes_search", "arguments" to "not a JSON object"))
            call.until { call.told("x-1").isNotEmpty() && call.told("x-2").isNotEmpty() }
            assertEquals("tool_unknown", call.told("x-1").single().getString("detail"))
            assertEquals("invalid_arguments", call.told("x-2").single().getString("detail"))
            assertTrue(call.hermes.bodies("/tools/invoke").isEmpty())
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun aPluginWithoutTheV3ContractGetsThe120Requests() = runBlocking {
        val call = Call(v2())
        try {
            var reads = 0
            call.hermes.invoke = { body, _ -> call.hermes.ok(JSONObject().put("request_id", body.getString("request_id")).put("tool_id", "b".repeat(64)).put("tool_name", "notes_search").put("status", "running")) }
            call.hermes.status = { id -> reads++;JSONObject().put("request_id", id).put("tool_id", "b".repeat(64)).put("tool_name", "notes_search").put("status", "completed").put("result", JSONObject().put("ok", true)) }
            call.start()
            call.model("v-1", "notes_search", json("query" to "groceries"))
            call.model("v-2", "invoke_tool", json("tool_id" to "b".repeat(64), "arguments" to "{\"query\":\"groceries\"}"))
            call.until(6000) { call.told("v-1").isNotEmpty() && call.told("v-2").size >= 2 }
            assertEquals("A name the plugin did not declare is not a tool here", "tool_unknown", call.told("v-1").single().getString("detail"))
            assertEquals(listOf("running", "completed"), call.told("v-2").map { it.getString("status") })
            assertEquals("A 1.2.0 receipt that is only just running is quiet", "SILENT", call.responses("v-2").first().getString("scheduling"))
            val sent = call.hermes.bodies("/tools/invoke").single()
            assertEquals(setOf("request_id", "tool_id", "arguments"), sent.keys().asSequence().toSet() - "approval")
            assertEquals("b".repeat(64), sent.getString("tool_id"))
            assertTrue("The 1.2.0 status read brought the result", reads >= 1)
            assertTrue("No updates channel on a 1.2.0 plugin", call.hermes.paths().none { it.endsWith("/updates") })
            timelineSafe(call)
        } finally { call.close() }
    }

    // REVIEW-E4-2 proofS3, inverted: the provider cancels the frame's last function (the owner barged in); the ready result is still spoken.
    @Test(timeout = 20000) fun aFrameWhoseLastFunctionIsCancelledIsStillSpoken() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                if (body.optString("tool") == "session_search") Thread.sleep(600)
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            call.server(json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "fast", "name" to "notes_search", "args" to json("query" to "groceries")))
                .put(json("id" to "slow", "name" to "session_search", "args" to json("query" to "invoices"))))))
            delay(300)
            call.server(json("toolCallCancellation" to json("ids" to JSONArray().put("slow"))))
            delay(2_000)
            assertEquals("WHEN_IDLE", call.responses("fast").single().getString("scheduling"))
            assertTrue("a cancelled function is never answered", call.responses("slow").isEmpty())
        } finally { call.close() }
    }

    // REVIEW-E4-2 proofH, inverted: a turn that opens like an earlier sentence plays its first audio at once; a real repeat is still held
    // from where its match is a few words long, and dropped.
    @Test(timeout = 15000) fun aTurnThatStartsLikeAnEarlierSentencePlaysItsFirstAudioAtOnce() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            fun said(text: String, n: Int) = json("outputTranscription" to json("text" to text), "modelTurn" to json("parts" to JSONArray().put(
                json("inlineData" to json("mimeType" to "audio/pcm;rate=24000", "data" to java.util.Base64.getEncoder().encodeToString(ByteArray(480) { n.toByte() }))))))
            call.content(said("I found one mention of your invoice.", 1))
            call.content(json("turnComplete" to true))
            call.content(said("I found", 2))
            delay(400)
            assertEquals("the new turn's first audio plays at once", listOf(1, 2), call.audio.map { it[0].toInt() })
            call.content(said(" three notes.", 3))
            delay(200)
            assertEquals(listOf(1, 2, 3), call.audio.map { it[0].toInt() })
            call.content(json("turnComplete" to true))
            call.content(said("I found", 4))
            call.content(said(" one mention of your", 5))
            call.content(json("outputTranscription" to json("text" to " invoice.")))
            call.content(json("turnComplete" to true))
            delay(200)
            // REVIEW-E5 P2-4: the guard never holds audio; the repeat is kept out of the captions only.
            assertEquals("every piece of audio plays as it comes", listOf(1, 2, 3, 4, 5), call.audio.map { it[0].toInt() })
        } finally { call.close() }
    }

    // Device round 3, F3 (c-readsFrame-1): a frame of three reads was answered one result at a time, and the model said the same answer four
    // times. Reads that all answer before the notice go in one tool response, and the model is asked to answer once.
    @Test(timeout = 20000) fun aFrameOfReadsIsAnsweredInOneToolResponse() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                when (body.optJSONObject("arguments")?.optString("query")) { "receipts" -> Thread.sleep(1_200);"invoices" -> Thread.sleep(2_200) }
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            val (socket, listener) = call.sessions.last()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "a", "name" to "notes_search", "args" to json("query" to "groceries")))
                .put(json("id" to "b", "name" to "notes_search", "args" to json("query" to "receipts")))
                .put(json("id" to "c", "name" to "session_search", "args" to json("query" to "invoices"))))).toString())
            call.until(6000) { listOf("a", "b", "c").all { call.responses(it).isNotEmpty() } }
            delay(800)
            val releases = call.toolResponses().filter { rows -> rows.any { it.getString("id") in setOf("a", "b", "c") } }
            assertEquals("one tool response for the frame", 1, releases.size)
            assertEquals(listOf("SILENT", "SILENT", "WHEN_IDLE"), releases.single().map { it.getString("scheduling") })
            assertEquals("the model is asked to answer once", 1, call.prompts().size)
        } finally { call.close() }
    }

    // Device round 3, F7 (d-readRemind-1): the calendar's result started a turn while the reminder the model had just asked for was still
    // running, and the model said "I've also set your reminder" before the reminder's failure came. A result waits while another call the
    // model made is still running, and both go in one tool response.
    @Test(timeout = 20000) fun noResultStartsATurnWhileAnotherCallTheModelMadeIsStillRunning() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                val write = body.optString("tool") == "t_hermes_notes_create"
                Thread.sleep(if (write) 900 else 200)
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")).apply { if (write) put("read_only", false).put("tool", "t_hermes_notes_create").put("tool_name", "t_hermes_notes_create") })
            }
            call.start()
            call.model("read", "notes_search", json("query" to "groceries"))
            delay(100)
            call.model("write", "t_hermes_notes_create", json("title" to "Synthetic reminder"))
            call.until(6000) { call.responses("read").isNotEmpty() && call.responses("write").isNotEmpty() }
            delay(500)
            val release = call.toolResponses().single { rows -> rows.any { it.getString("id") == "read" } }
            assertEquals("the read's result waited for the write's", listOf("read", "write"), release.map { it.getString("id") })
            assertEquals(listOf("SILENT", "WHEN_IDLE"), release.map { it.getString("scheduling") })
            assertEquals(1, call.prompts().size)
        } finally { call.close() }
    }

    // Device round 3, F4 (d-raw-2): "change my favourite colour to green, then look it up" made one frame [write, read]; the read answered
    // first with the old value. A call after a write in its frame runs once the write has its result.
    @Test(timeout = 20000) fun aReadAfterAWriteInItsFrameRunsAfterTheWritesResult() = runBlocking {
        val call = Call(v3())
        try {
            val writeDone = AtomicLong(0);val readStarted = AtomicLong(0)
            call.hermes.invoke = { body, _ ->
                val write = body.optString("tool") == "t_hermes_notes_create"
                if (write) { Thread.sleep(600);writeDone.set(System.nanoTime()) } else readStarted.compareAndSet(0, System.nanoTime())
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")).apply { if (write) put("read_only", false).put("tool", "t_hermes_notes_create").put("tool_name", "t_hermes_notes_create") })
            }
            call.start()
            val (socket, listener) = call.firstSession()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "w-1", "name" to "t_hermes_notes_create", "args" to json("title" to "Favourite colour green")))
                .put(json("id" to "r-1", "name" to "notes_search", "args" to json("query" to "favourite colour"))))).toString())
            call.until(6000) { call.told("r-1").isNotEmpty() && call.told("w-1").isNotEmpty() }
            assertTrue("the read reached Hermes after the write's result", readStarted.get() >= writeDone.get() && writeDone.get() > 0)
            val release = call.toolResponses().single { rows -> rows.any { it.getString("id") == "r-1" } }
            assertEquals("both results in one tool response", setOf("w-1", "r-1"), release.map { it.getString("id") }.toSet())
        } finally { call.close() }
    }

    // REVIEW-E5 P2-4 (proofA, inverted; Root's decision): the guard never holds, delays or drops audio. A sentence that only starts like an
    // earlier one, with 11 s of audio before its words go on, is heard at once and in full, and its words are in the captions; a repeat is
    // kept out of the captions only.
    @Test(timeout = 15000) fun theRepeatGuardNeverHoldsOrDropsAudio() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            fun pcm(n: Int, size: Int) = json("parts" to JSONArray().put(json("inlineData" to json("mimeType" to "audio/pcm;rate=24000",
                "data" to java.util.Base64.getEncoder().encodeToString(ByteArray(size) { n.toByte() })))))
            call.content(json("outputTranscription" to json("text" to "I am still waiting for your approval on the screen."), "modelTurn" to pcm(1, 4800)))
            call.content(json("turnComplete" to true))
            call.content(json("outputTranscription" to json("text" to "I am still waiting for"), "modelTurn" to pcm(2, 4800)))
            val before = call.audio.size
            repeat(11) { call.content(json("modelTurn" to pcm(3, 48_000))) }
            assertEquals("the audio is played as it comes", before + 11, call.audio.size)
            call.content(json("outputTranscription" to json("text" to " your answer before I book the flight."), "modelTurn" to pcm(4, 4800)))
            call.content(json("outputTranscription" to json("text" to " Here is the list."), "modelTurn" to pcm(5, 4800)))
            call.content(json("turnComplete" to true))
            delay(300)
            assertEquals(listOf(1, 2, 3, 4, 5), call.audio.map { it[0].toInt() }.distinct())
            val said = call.events.filter { it.optString("type") == "transcript" && it.optString("role") == "assistant" }.joinToString("") { it.optString("text") }
            assertTrue("the sentence that was no repeat is in the captions: $said", said.contains("I am still waiting for your answer before I book the flight."))
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun aRepeatIsKeptOutOfTheCaptionsButItsAudioPlays() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            fun pcm(n: Int, size: Int) = json("inlineData" to json("mimeType" to "audio/pcm;rate=24000", "data" to java.util.Base64.getEncoder().encodeToString(ByteArray(size) { n.toByte() })))
            fun said(text: String, n: Int) = json("outputTranscription" to json("text" to text), "modelTurn" to json("parts" to JSONArray().put(pcm(n, 480))))
            call.content(said("I'm still waiting for your approval on the screen.", 1))
            call.content(json("turnComplete" to true))
            call.content(said("I'm still waiting for your approval", 2))
            repeat(3) { call.content(json("modelTurn" to json("parts" to JSONArray().put(pcm(3, 192_000))))) }
            call.content(json("outputTranscription" to json("text" to " on the screen.")))
            call.content(json("turnComplete" to true))
            delay(300)
            assertEquals("all of it is heard, in order", listOf(1, 2, 3), call.audio.map { it[0].toInt() }.distinct())
            val said = call.events.filter { it.optString("type") == "transcript" && it.optString("role") == "assistant" }.joinToString("") { it.optString("text") }
            assertEquals("the repeat is written once", "I'm still waiting for your approval on the screen.", said)
        } finally { call.close() }
    }

    // REVIEW-E5 P2-1 (proofN, inverted): a frame of slow reads gets one "still running" turn: every call near its notice time is told in the
    // same release.
    @Test(timeout = 25000) fun aFrameOfSlowReadsGetsOneStillRunningTurn() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> Thread.sleep(6_000);call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id"))) }
            call.start()
            val (socket, listener) = call.sessions.last()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "a", "name" to "notes_search", "args" to json("query" to "groceries")))
                .put(json("id" to "b", "name" to "notes_search", "args" to json("query" to "receipts")))
                .put(json("id" to "c", "name" to "session_search", "args" to json("query" to "invoices"))))).toString())
            delay(4_500)
            val notices = call.toolResponses().filter { rows -> rows.any { it.getJSONObject("response").optString("status") == "still_running" } }
            assertEquals("one release", 1, notices.size)
            assertEquals(setOf("a", "b", "c"), notices.single().map { it.getString("id") }.toSet())
            assertEquals("one prompt", 1, call.prompts().size)
        } finally { call.close() }
    }

    // REVIEW-E5 P2-2 (proofH, inverted): a call already told "still running" holds nothing: a later, unrelated ready answer goes at once.
    @Test(timeout = 30000) fun aCallToldStillRunningHoldsNoLaterAnswer() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                if (body.optString("tool") == "session_search") Thread.sleep(7_000)
                call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            call.model("slow", "session_search", json("query" to "invoices"))
            call.until(6_000) { call.prompts().any { it.getString("id") == "slow" } }
            val asked = System.currentTimeMillis()
            call.model("fast", "notes_search", json("query" to "groceries"))
            call.until(4_000) { call.responses("fast").isNotEmpty() }
            val waited = System.currentTimeMillis() - asked
            assertTrue("the ready answer waited $waited ms", waited < 1_500)
            assertEquals("WHEN_IDLE", call.responses("fast").single().getString("scheduling"))
            assertFalse("the slow call was still running", call.told("slow").any { it.getString("status") == "completed" })
            call.until(8_000) { call.told("slow").any { it.getString("status") == "completed" } }
        } finally { call.close() }
    }

    // REVIEW-E5 P2-3 (proofW, inverted): a call whose approval is still settling holds nothing: the ready read is answered at once, and the
    // approval is said after its settle because it is still open.
    @Test(timeout = 20000) fun aReadyReadIsAnsweredAtOnceNextToAnApprovalStillSettling() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                if (body.optString("tool") == "t_hermes_notes_create") call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id")))
                else call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            val (socket, listener) = call.sessions.last()
            val asked = System.currentTimeMillis()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "r-1", "name" to "notes_search", "args" to json("query" to "groceries")))
                .put(json("id" to "w-1", "name" to "t_hermes_notes_create", "args" to json("title" to "Synthetic note"))))).toString())
            call.until(3_000) { call.responses("r-1").isNotEmpty() }
            val answered = System.currentTimeMillis() - asked
            assertTrue("the ready read waited $answered ms", answered < 1_500)
            assertEquals("WHEN_IDLE", call.responses("r-1").single().getString("scheduling"))
            call.until(7_000) { call.responses("w-1").isNotEmpty() }
            assertEquals("needs_approval", call.told("w-1").single().getString("status"))
            assertEquals("WHEN_IDLE", call.responses("w-1").single().getString("scheduling"))
        } finally { call.close() }
    }

    // REVIEW-E5 P3-1: a release is built as it is sent: a function the provider cancelled while its release waited in the queue (the writer
    // stalled) is left out, so a cancelled call is never answered.
    @Test(timeout = 20000) fun aCallCancelledWhileItsReleaseWaitsIsNotAnswered() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            val gate = java.util.concurrent.CountDownLatch(1)
            call.holdToolResponses = gate
            call.model("a", "notes_search", json("query" to "groceries"))
            call.until { call.responses("a").isNotEmpty() }
            call.model("c", "notes_search", json("query" to "receipts"))
            delay(1_000)
            call.server(json("toolCallCancellation" to json("ids" to JSONArray().put("c"))))
            delay(200)
            call.holdToolResponses = null;gate.countDown()
            delay(1_500)
            assertTrue("the cancelled call was answered: ${call.responses("c")}", call.responses("c").isEmpty())
        } finally { call.close() }
    }

    // REVIEW-E5 P3-2: a read waiting for an approval-needing write of its frame gets no "still running" of its own; the write's approval is
    // what the owner hears.
    @Test(timeout = 20000) fun aCallWaitingOnItsFramesWriteGetsNoNoticeOfItsOwn() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                if (body.optString("tool") == "t_hermes_notes_create") call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id")))
                else call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            val (socket, listener) = call.sessions.last()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "w-1", "name" to "t_hermes_notes_create", "args" to json("title" to "Synthetic note")))
                .put(json("id" to "r-1", "name" to "notes_search", "args" to json("query" to "notes"))))).toString())
            call.until(7_000) { call.responses("w-1").isNotEmpty() }
            delay(500)
            assertEquals("needs_approval", call.told("w-1").single().getString("status"))
            assertTrue("the waiting read was told: ${call.told("r-1")}", call.told("r-1").isEmpty())
        } finally { call.close() }
    }

    // E5 follow-up (the engine): three reads of one frame that Hermes answers at about 6.0, 6.2 and 6.5 s (their results come by the
    // updates channel, as Hermes sends them) are one "still running" turn and then one answer: two prompts in all.
    @Test(timeout = 25000) fun aSlowFrameOfReadsIsOneStillRunningTurnThenOneAnswer() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
            call.start()
            val (socket, listener) = call.sessions.last()
            val asked = System.currentTimeMillis()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "a", "name" to "notes_search", "args" to json("query" to "groceries")))
                .put(json("id" to "b", "name" to "notes_search", "args" to json("query" to "receipts")))
                .put(json("id" to "c", "name" to "notes_search", "args" to json("query" to "invoices"))))).toString())
            for ((id, at) in listOf("a" to 6_000L, "b" to 6_200L, "c" to 6_500L)) {
                delay((asked + at - System.currentTimeMillis()).coerceAtLeast(0))
                val completed = fixture("updates_page").getJSONArray("events").getJSONObject(2).put("request_id", call.requestId(id))
                call.hermes.pages += JSONObject(fixture("updates_page").toString()).put("events", JSONArray().put(completed)).put("closed", false)
            }
            call.until(5_000) { listOf("a", "b", "c").all { id -> call.told(id).any { it.getString("status") == "completed" } } }
            delay(1_500)
            val notices = call.toolResponses().filter { rows -> rows.any { it.getJSONObject("response").optString("status") == "still_running" } }
            assertEquals("one notice for the frame", 1, notices.size)
            val answers = call.toolResponses().filter { rows -> rows.any { it.getJSONObject("response").optString("status") == "completed" } }
            assertEquals("one answer for the frame", 1, answers.size)
            assertEquals(setOf("a", "b", "c"), answers.single().map { it.getString("id") }.toSet())
            assertEquals("two prompts in all", 2, call.prompts().size)
        } finally { call.close() }
    }

    // REVIEW-E5-2 P2-1 (proofQ, inverted): a read queued behind its frame's write that waits for an approval holds only its own frame:
    // another frame's quick question is answered at once (before: about 6 s later, at the queued read's CALL_HOLD_MS).
    @Test(timeout = 30000) fun aReadQueuedBehindItsFramesWriteHoldsNoOtherFramesAnswer() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ ->
                if (body.optString("tool") == "t_hermes_notes_create") call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id")))
                else call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            val (socket, listener) = call.sessions.last()
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "w-1", "name" to "t_hermes_notes_create", "args" to json("title" to "Synthetic note")))
                .put(json("id" to "r-1", "name" to "notes_search", "args" to json("query" to "notes"))))).toString())
            call.until(8_000) { call.prompts().any { it.getString("id") == "w-1" } }   // the approval is said after its settle
            val asked = System.currentTimeMillis()
            call.model("r-2", "notes_search", json("query" to "weather"))           // another frame: a quick question
            call.until(12_000) { call.responses("r-2").isNotEmpty() }
            val waited = System.currentTimeMillis() - asked
            assertTrue("another frame's ready answer waited $waited ms for a read queued behind an approval", waited < 1_500)
            assertTrue("the read still waits for the write", call.told("r-1").none { !it.optBoolean("will_update", true) })
        } finally { call.close() }
    }

    // REVIEW-E5-2 P3-2: a sentence that starts like one of an earlier turn, cut off by the owner or by the session's end, may have been heard
    // (its audio always plays): its held caption is given back before the interruption, in the turn that was cut (before: dropped).
    @Test(timeout = 20000) fun aHeldCaptionCutOffIsGivenBackBeforeTheInterruption() = runBlocking {
        val line = "I searched your past conversations, but I couldn't find any mentions of invoices."
        val start = "I searched your past conversations"
        val shown = mutableMapOf<String, List<String>>()
        for (cut in listOf("owner", "session")) {
            val call = Call(v3())
            try {
                call.start()
                call.content(json("turnComplete" to true))
                call.content(json("outputTranscription" to json("text" to line)));call.content(json("turnComplete" to true))
                call.content(json("outputTranscription" to json("text" to start)))
                if (cut == "owner") call.content(json("interrupted" to true))
                else { val (socket, listener) = call.sessions.last();listener.onClosing(socket, 1001, "Going away") }
                call.until { call.events.any { it.optString("type") == "interrupted" } }
                delay(200)
                shown[cut] = call.events.filter { it.optString("type") == "interrupted" || it.optString("type") == "transcript" && it.optString("role") == "assistant" && it.optString("text").isNotBlank() }
                    .map { if (it.optString("type") == "interrupted") "|" else it.optString("text") }.take(3)
            } finally { call.close() }
        }
        assertEquals(mapOf("owner" to listOf(line, start, "|"), "session" to listOf(line, start, "|")), shown)
    }

    // Device round 4, D2: round 4's cut, on the call's own clock. The whole 724-character answer came within 5.6 s of its first audio, with
    // its ~39.9 s of audio (the greeting played at 18.1 characters a second; Gemini Live gives transcription no ordering against audio); the
    // owner cut in 12.3 s after the audio began. The
    // interruption says how much played of how much came, and the caption keeps that share, cut at a word and marked (before: the whole
    // answer).
    private val tramWords = (1..30).joinToString(" ") { "Tram twenty eight climbs through the old district on its route number $it." }.take(724).trimEnd()

    private fun audioFrame(text: String) = json("modelTurn" to json("parts" to JSONArray().put(json("inlineData" to json("mimeType" to "audio/pcm;rate=24000",
        "data" to java.util.Base64.getEncoder().encodeToString(ByteArray(48 * 998)))))), "outputTranscription" to json("text" to text))

    private fun replyCaption(call: Call) = call.events.filter { it.optString("type") == "transcript" && it.optString("role") == "assistant" }.joinToString("") { it.optString("text") }

    @Test(timeout = 30000) fun aCutReplyKeepsOnlyTheWordsThatPlayed() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val call = Call(v3(), clock = { now.get() })
        try {
            call.start()
            call.content(json("turnComplete" to true))
            val start = now.get()
            val pieces = tramWords.chunked((tramWords.length + 39) / 40)
            for (piece in pieces) { now.addAndGet(140);call.content(audioFrame(piece)) }
            now.set(start + 12_300)
            call.content(json("interrupted" to true))
            call.until { call.events.any { it.optString("type") == "interrupted" } }
            val cut = call.events.first { it.optString("type") == "interrupted" }
            assertEquals("the reply's audio, as it came", pieces.size * 998L, cut.getLong("received_ms"))
            assertEquals("played by the cut", 12_300L - 140, cut.getLong("played_ms"))
            val kept = playedCaption(replyCaption(call), cut.getLong("played_ms"), cut.getLong("received_ms"))
            assertTrue("about 12.3 s of speech (round 4: 210-235 heard), got ${kept.length}: $kept", kept.length in 190..250)
            assertTrue(kept.endsWith("…"));assertTrue("cut at a word", tramWords.startsWith(kept.removeSuffix("…")) && tramWords[kept.length - 1] == ' ')
        } finally { call.close() }
    }

    // Device round 4, D2, the same path on Grok: its response ends (turnComplete) when generation ends, while its audio still plays. The
    // reply then ends once its audio has played; the owner's cut before that is a cut with what played, not a finished reply.
    @Test(timeout = 30000) fun aReplyWhoseWordsAllCameEndsOnlyWhenItsAudioHasPlayed() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val call = Call(v3(), clock = { now.get() })
        try {
            call.start()
            call.content(json("turnComplete" to true))
            val start = now.get()
            for (piece in tramWords.chunked((tramWords.length + 39) / 40)) { now.addAndGet(140);call.content(audioFrame(piece)) }
            val ended = call.events.count { it.optString("type") == "turn_complete" }
            call.content(json("turnComplete" to true))
            delay(300)
            assertEquals("no end while its audio plays", ended, call.events.count { it.optString("type") == "turn_complete" })
            now.set(start + 12_300)
            val (socket, listener) = call.sessions.last()
            listener.onMessage(socket, json("serverContent" to json("interrupted" to true)).toString())
            call.until { call.events.any { it.optString("type") == "interrupted" } }
            assertEquals(12_300L - 140, call.events.first { it.optString("type") == "interrupted" }.getLong("played_ms"))
            delay(300)
            assertEquals("the cut, not an end", ended, call.events.count { it.optString("type") == "turn_complete" })
        } finally { call.close() }
    }

    // Device round 4, D2 and RepeatGuard: a cut turn's sentences count as said only as far as its audio played. The next turn saying the
    // sentence that never played shows it; the one that played is still held as a repeat (before: both counted as said).
    @Test(timeout = 30000) fun aSentenceThatNeverPlayedMayBeSaidAgain() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val call = Call(v3(), clock = { now.get() })
        try {
            call.start()
            call.content(json("turnComplete" to true))
            val played = "The first sentence reached the speaker in full. "
            val unplayed = "This second sentence never reached the speaker at all."
            val start = now.get()
            now.addAndGet(100);call.content(audioFrame(played))
            now.addAndGet(100);call.content(audioFrame(unplayed))
            now.set(start + 1_300)
            call.content(json("interrupted" to true))
            call.until { call.events.any { it.optString("type") == "interrupted" } }
            call.content(json("turnComplete" to true))
            val before = call.events.size
            call.content(json("outputTranscription" to json("text" to unplayed)))
            call.content(json("outputTranscription" to json("text" to " " + played.trim())))
            call.content(json("turnComplete" to true))
            delay(300)
            val shown = call.events.drop(before).filter { it.optString("type") == "transcript" && it.optString("role") == "assistant" }.joinToString("") { it.optString("text") }
            assertTrue("the sentence that never played is shown: $shown", unplayed in shown)
            assertFalse("the one that played is held as a repeat: $shown", played.trim() in shown)
        } finally { call.close() }
    }

    // Device round 4, D2, in round 4's real order: the owner's speech starts (voice activity), then the provider's interruption, then its
    // turn's end. The figures come on the first cut; the second counts only audio since it (none), so it never trims again; the reply ends once.
    @Test(timeout = 30000) fun aCutInRound4sOrderCarriesItsFiguresOnce() = runBlocking {
        val now = java.util.concurrent.atomic.AtomicLong(1_000_000L)
        val call = Call(v3(), clock = { now.get() })
        try {
            call.start()
            call.content(json("turnComplete" to true))
            val start = now.get()
            for (piece in tramWords.chunked((tramWords.length + 39) / 40)) { now.addAndGet(140);call.content(audioFrame(piece)) }
            now.set(start + 12_300)
            val ended = call.events.count { it.optString("type") == "turn_complete" }
            call.server(json("voiceActivity" to json("type" to "ACTIVITY_START")))
            call.content(json("interrupted" to true))
            call.content(json("turnComplete" to true))
            call.until { call.events.count { it.optString("type") == "interrupted" } >= 2 }
            delay(300)
            val cuts = call.events.filter { it.optString("type") == "interrupted" }
            assertEquals(12_300L - 140, cuts[0].getLong("played_ms"));assertTrue(cuts[0].getLong("received_ms") > 30_000)
            assertEquals("the second cut counts only audio since the first", 0L, cuts[1].getLong("received_ms"))
            assertEquals("the reply ends once", ended + 1, call.events.count { it.optString("type") == "turn_complete" })
        } finally { call.close() }
    }

    // REVIEW-E7 P2-1, Root's option (a): the owner types while the model's reply still plays (its generation ended; its turn's end waits for
    // its audio). The reply ends first: its caption turn closes whole, then the typed line starts the next turn with the next reply, in order.
    @Test(timeout = 30000) fun aLineTypedWhileTheReplyPlaysStartsTheNextTurn() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            val from = call.events.size
            call.content(audioFrame("The first answer has three parts."))
            call.content(audioFrame(" Part one is short."))
            call.content(audioFrame(" Part two is longer."))
            call.content(json("turnComplete" to true))                         // about 3 s of its audio still to play
            delay(300)
            assertTrue("typed", call.voice.sendText("And the second question?"))
            call.content(audioFrame("The second answer."))
            delay(200)
            val written = captionTurns(call.events.drop(from)).map { turn ->
                mutableListOf<JSONObject>().also { out -> finishDirectTranscriptTurn("call", "chat", 7L, turn, 0L) { out += it } }.map { it.getString("role") to it.getString("text") }
            }
            assertEquals(listOf(listOf("assistant" to "The first answer has three parts. Part one is short. Part two is longer."),
                listOf("user" to "And the second question?", "assistant" to "The second answer.")), written)
        } finally { call.close() }
    }

    /** The service's caption turns: each "transcript" accumulated per role until its turn's end ("turn_complete"); the open turn last. */
    private fun captionTurns(events: List<JSONObject>): List<MutableMap<String, String>> {
        val turns = mutableListOf(mutableMapOf<String, String>())
        for (e in events) when (e.optString("type")) {
            "transcript" -> turns.last()[e.getString("role")] = accumulatedCaption(turns.last()[e.getString("role")].orEmpty(), e.getString("text"))
            "turn_complete" -> if (turns.last().isNotEmpty()) turns += mutableMapOf<String, String>()
        }
        return turns.filter { it.isNotEmpty() }
    }

    /**
     * BeaconCallService's caption path for a direct call, step for step with its own functions: a "transcript" is accumulated per role
     * (accumulatedCaption), shown (withTranscript) and synced live (directCaption); "interrupted" marks the live reply interrupted on screen
     * (handleControl), cuts the captions (cutCaptions) and ends the turn (interruptsReply, finishDirectTranscriptTurn: shown and synced, then
     * the cut's interruption); "turn_complete" ends it. The sync is the call's NativeCallTranscriptSync, against a recorder of what Hermes gets.
     */
    private class ServiceCaptions(scope: CoroutineScope) {
        val uploads = CopyOnWriteArrayList<JSONObject>()
        @Volatile var finalized: JSONObject? = null
        val sync = NativeCallTranscriptSync({ path, _, body ->
            if (path.endsWith("/events")) body!!.getJSONArray("events").let { a -> for (i in 0 until a.length()) uploads += a.getJSONObject(i) }
            else if (path.endsWith("/finalize")) finalized = JSONObject(body.toString())
            JSONObject().put("stored", true).put("closed", true).put("transcript_status", "saved")
        }, "call", scope, {})
        var state = CallState(active = true, callId = "call")
        private val captions = mutableMapOf<String, String>()
        private var turn = 0L
        fun event(value: JSONObject) = when (value.optString("type")) {
            "transcript" -> {
                val role = value.getString("role");val text = accumulatedCaption(captions[role].orEmpty(), value.getString("text"));captions[role] = text
                val caption = directCaption(JSONObject(value.toString()), "call", "chat", turn, text)
                sync.event(JSONObject(caption.toString()).put("at_ms", 0));show(caption)
            }
            "interrupted" -> {
                state = state.copy(transcript = "", transcripts = state.transcripts.map { if (!it.final && it.role == "assistant") it.copy(interrupted = true) else it })
                cutCaptions(captions, value);finish(true)
            }
            "turn_complete" -> finish(false)
            else -> Unit
        }
        private fun show(value: JSONObject) { state = state.withTranscript(value, "chat", "call") }
        private fun finish(interrupted: Boolean) {
            val cut = interruptsReply(interrupted, captions);val at = turn
            turn = finishDirectTranscriptTurn("call", "chat", turn, captions, 0L, cut) { show(it);sync.event(it) }
            if (cut) sync.event(json("event_id" to "call:assistant:interrupt:$at", "turn_id" to at.toString(), "type" to "interrupted", "interrupted" to true, "at_ms" to 0))
        }
        /** The plugin's finalize rule (mobile.py finalize, 1.2.0): each line group with no final makes the call "partial". */
        fun unfinalized() = uploads.filter { it.optString("type") == "transcript" }
            .groupBy { it.optString("display_event_id").ifBlank { "call:" + it.optString("role") + ":" + it.optString("turn_id") } }.count { (_, g) -> g.none { it.optBoolean("final") } }
    }

    private suspend fun captionsAtHermes(events: List<JSONObject>): ServiceCaptions {
        val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val service = ServiceCaptions(worker)
        try { for (e in events) service.event(e);assertTrue(withTimeout(20000) { service.sync.finish() }) } finally { worker.cancel() }
        return service
    }

    // REVIEW-E7 P2-2 (the review's proofP): a cut before anything of the reply played, its words ahead of its audio. Nothing played, no
    // assistant line: none on screen, none in what Hermes gets, and no line left without a final, so the call is not saved "partial".
    @Test(timeout = 30000) fun aCutBeforeAnythingPlayedLeavesNoAssistantLine() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            val from = call.events.size
            call.content(json("outputTranscription" to json("text" to "Here is the long answer you never heard.")))   // words first, no audio yet
            call.content(json("interrupted" to true))
            call.until { call.events.any { it.optString("type") == "interrupted" } }
            val events = call.events.drop(from)
            assertTrue("its words were shown live", events.any { it.optString("type") == "transcript" && it.optString("role") == "assistant" })
            val service = captionsAtHermes(events)
            assertEquals("no assistant line on screen", emptyList<CallTranscript>(), service.state.transcripts.filter { it.role == "assistant" })
            assertEquals("none at Hermes", emptyList<JSONObject>(), service.uploads.filter { it.optString("type") == "transcript" && it.optString("role") == "assistant" })
            assertEquals("no line without a final", 0, service.unfinalized())
            assertFalse("not saved partial", service.finalized!!.getBoolean("incomplete"))
        } finally { call.close() }
    }

    // REVIEW-E7 P2-2 (the review's proofP2): round 4's two-event order with the provider still sending between them. The owner's speech cuts
    // the playing reply (its share kept, a final); the reply's next words arrive; the provider's interruption has no audio since the first cut,
    // so those words are withdrawn: on screen and at Hermes only the played share, every line final, the call not "partial".
    @Test(timeout = 30000) fun wordsBetweenTheOwnersCutAndTheProvidersAreWithdrawn() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            val from = call.events.size
            call.content(audioFrame("Here is the start of the answer."))              // about 1 s of audio, playing
            delay(200)
            call.server(json("voiceActivity" to json("type" to "ACTIVITY_START")))   // the owner speaks: the first cut
            call.until { call.events.any { it.optString("type") == "interrupted" } }
            call.content(json("outputTranscription" to json("text" to " And here is more you never heard.")))
            call.content(json("interrupted" to true))
            call.until { call.events.count { it.optString("type") == "interrupted" } >= 2 }
            val service = captionsAtHermes(call.events.drop(from))
            val shown = service.state.transcripts.filter { it.role == "assistant" }
            assertEquals("one assistant line on screen: $shown", 1, shown.size)
            assertTrue("the played share, final and cut: $shown", shown[0].final && shown[0].interrupted && shown[0].text.endsWith("…") &&
                "Here is the start of the answer.".startsWith(shown[0].text.removeSuffix("…")))
            val stored = service.uploads.filter { it.optString("type") == "transcript" && it.optString("role") == "assistant" }
            assertEquals("Hermes gets that line only", listOf(shown[0].text to true), stored.map { it.getString("text") to it.optBoolean("final") })
            assertEquals("no line without a final", 0, service.unfinalized())
            assertFalse("not saved partial", service.finalized!!.getBoolean("incomplete"))
        } finally { call.close() }
    }
}
