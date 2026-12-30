package dev.hermes.android.voice

import dev.hermes.android.core.json
import kotlinx.coroutines.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.SocketPolicy
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Contract v3 while Hermes is out of reach: a lost answer is a state, the same request brings the result, and the return is said once. */
class CallToolFlowV3OutageTest : CallToolFlowV3Base() {
    @Test(timeout = 15000) fun anEarlyEmptyUpdatesReplyCannotSpinAnIdleCall() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.updatesHold = java.util.concurrent.CountDownLatch(0)
            call.start()
            fun polls() = call.hermes.paths().count { it.endsWith("/updates") }
            call.until { polls() >= 1 }
            val before = polls()
            val start = System.nanoTime()
            delay(3500)
            val extra = polls() - before
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            println("EARLY_EMPTY requests=$extra elapsed_ms=$elapsedMs")
            assertTrue("Additional early-empty polls in ${elapsedMs}ms: $extra", extra in 1..2)
            call.until(3000) { polls() > before + extra }
        } finally { call.close() }
    }

    @Test(timeout = 24000) fun uncertainGatewayReceiptIsReadUntilHermesSettlesTheSameRequestOnce() = runBlocking {
        for (terminal in listOf("completed", "failed")) {
            val call = Call(v3())
            val release = java.util.concurrent.atomic.AtomicBoolean()
            try {
                fun receipt(id: String, status: String) = fixture(if (status == "completed") "invoke_completed" else "invoke_running")
                    .put("request_id", id).put("status", status).apply {
                        if (status == "failed") put("result", json("error" to "Synthetic native refusal"))
                    }
                call.hermes.invoke = { body, _ -> call.hermes.ok(receipt(body.getString("request_id"), "running")).setHeadersDelay(250, TimeUnit.MILLISECONDS) }
                call.hermes.status = { id -> receipt(id, if (release.get()) terminal else "running") }
                call.start()
                call.model("late-read", "notes_search", json("query" to "fixture"))
                call.until { call.told("late-read").any { it.optString("status") == "running" } }
                call.hermes.down = true
                call.until(7000) { call.told("late-read").any { it.optString("status") == "lost_result" } }
                release.set(true)
                call.hermes.down = false
                call.until(6000) { call.told("late-read").any { it.optString("status") == terminal } }
                delay(250)
                val replies = call.told("late-read")
                assertTrue(replies.first().getBoolean("will_update"))
                assertEquals(listOf(terminal), replies.filter { !it.getBoolean("will_update") }.map { it.getString("status") })
                val answer = replies.single { !it.getBoolean("will_update") }
                assertEquals(call.requestId("late-read"), answer.getString("request_id"))
                assertEquals(receipt(call.requestId("late-read"), terminal).getJSONObject("result").toString(), answer.getJSONObject("result").toString())
                assertEquals(1, call.hermes.bodies("/tools/invoke").size)
            } catch (failure: AssertionError) {
                throw AssertionError("terminal=$terminal, replies=${call.told("late-read")}, requests=${call.hermes.paths().distinct()}", failure)
            } finally { call.close() }
        }
    }

    @Test(timeout = 22000) fun aLostResultIsReadAgainIfTheFirstRecoveryReadIsStillRunning() = runBlocking {
        val call = Call(v3())
        val ready = java.util.concurrent.atomic.AtomicBoolean()
        val statusReads = java.util.concurrent.atomic.AtomicInteger()
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
            call.hermes.status = { id ->
                statusReads.incrementAndGet()
                fixture(if (ready.get()) "invoke_completed" else "invoke_running").put("request_id", id)
            }
            call.start()
            call.model("lost-read", "notes_search", json("query" to "fixture"))
            call.until { call.told("lost-read").any { it.optString("status") == "running" } }
            call.hermes.down = true
            call.until(7000) { call.told("lost-read").any { it.optString("status") == "lost_result" } }
            call.hermes.down = false
            call.until(6000) { statusReads.get() >= 1 }
            ready.set(true)
            call.until(6000) { call.told("lost-read").any { it.optString("status") == "completed" } }
            assertEquals(1, call.hermes.bodies("/tools/invoke").size)
            assertEquals(1, call.told("lost-read").count { !it.getBoolean("will_update") })
        } finally { call.close() }
    }

    // REVIEW-INT-121-2 finding 4: the call says whether Hermes can be reached now, not what a state that is already out of date said.
    @Test(timeout = 15000) fun theLinkLineFollowsTheLinkNotALateState() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            // The race: a function's hermes_unreachable reaches the tool window after another answer brought the link back.
            val window = DirectVoice::class.java.getDeclaredMethod("toolWindow", String::class.java, String::class.java, JSONObject::class.java).apply { isAccessible = true }
            window.invoke(call.voice, "late-1", "notes_search", fixture("link_state_hermes_unreachable"))
            assertEquals(listOf(true), call.events.filter { it.optString("type") == "hermes_link" }.map { it.getBoolean("reachable") })
        } finally { call.close() }
    }

    // Device round 2, item 3: resultLost said "I'm having trouble reaching Hermes" once per waiting function, each in a turn of its own. One
    // outage, one spoken link state: every other function waiting on Hermes when it began learns it quietly. A question asked after the owner
    // heard of the outage is a new request: it hears on its own that it cannot reach Hermes now (REVIEW-E5-3 P2-1, Root's decision; before,
    // it learned it quietly too and nothing was spoken for it until Hermes came back).
    @Test(timeout = 20000) fun oneOutageIsSpokenOnceWhateverWaitsOnHermes() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
            call.start()
            call.model("f-1", "notes_search", json("query" to "groceries"))
            call.model("w-1", "hermes_work", json("text" to "Draft the synthetic report."))
            call.until { call.told("f-1").isNotEmpty() && call.told("w-1").isNotEmpty() }
            call.hermes.down = true
            call.until(6000) { call.responses("f-1").size >= 2 && call.responses("w-1").size >= 2 }
            call.model("f-2", "session_search", json("query" to "invoices"))
            call.until { call.responses("f-2").isNotEmpty() }
            delay(700)
            fun states(vararg ids: String) = ids.flatMap { id -> call.responses(id).filter { it.getJSONObject("response").optString("status") in setOf("hermes_unreachable", "lost_result") } }
            val waiting = states("f-1", "w-1")
            assertEquals(waiting.toString(), 2, waiting.size)
            assertEquals("one spoken link state for the functions waiting when the outage began", 1, waiting.count { it.getString("scheduling") == "WHEN_IDLE" })
            val asked = states("f-2")
            assertEquals("the question asked after the owner heard of the outage hears so on its own", listOf("WHEN_IDLE"), asked.map { it.getString("scheduling") })
            assertTrue("the call's own mark never reaches the model", (waiting + asked).none { it.getJSONObject("response").has(QUIET_STATE) })
        } finally { call.close() }
    }

    // Device round 1, item 4: an outage longer than the provider's reconnect ended the call ("The call dropped"). A reconnect now goes on
    // with the context the call verified, and the result owed comes once Hermes is back.
    @Test(timeout = 40000) fun aCallRidesOutAHermesOutageAcrossProviderReconnects() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.hermes.down = true
            call.model("f-1", "notes_search", json("query" to "groceries"))
            call.until(6000) { call.told("f-1").any { it.optString("status") == "hermes_unreachable" } }
            repeat(3) {
                val setups = call.frames.count { it.has("setup") }
                val (socket, listener) = call.sessions.last()
                listener.onClosing(socket, 1000, "Synthetic provider reconnect")
                call.until(6000) { call.frames.count { it.has("setup") } > setups }
            }
            assertTrue(call.failures.toString(), call.failures.isEmpty())
            call.hermes.down = false
            call.until(10_000) { call.frames.any { it.toString().contains("Verified earlier notes_search tool outcome") && it.toString().contains("completed") } }
            assertTrue(call.failures.toString(), call.failures.isEmpty())
        } finally { call.close() }
    }

    // Device round 1, item 4: the upper bound. Hermes out of reach for the whole limit ends the call with the "Hermes didn't answer" line.
    @Test(timeout = 15000) fun aHermesOutageEndsTheCallOnlyAfterItsLimit() = runBlocking {
        val call = Call(v3())
        try {
            call.voice.outageLimitMs = 1500
            call.start()
            call.hermes.down = true
            call.until(8000) { call.failures.isNotEmpty() }
            // REVIEW-E3 finding 4: the phone could not get through, so the line says that, not that Hermes did not answer.
            assertEquals(listOf(dev.hermes.android.data.APP_CONNECTION_ERROR), call.failures.toList())
        } finally { call.close() }
    }

    // Device round 1, item 6: while an approval waited, the model was told the link was lost but the call's tool log had nothing for
    // 47.6 s. The state reaches the log within 5 s; the card and its chip stay as they are.
    @Test(timeout = 15000) fun aLinkStateDuringAnApprovalReachesTheToolLogWithinFiveSeconds() = runBlocking {
        val call = Call(v3())
        val approvalWrite = java.util.concurrent.CountDownLatch(1)
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id"))) }
            call.start()
            call.holdToolResponses = approvalWrite
            call.model("f-2", "t_hermes_notes_create", json("title" to "Synthetic note"))
            fun providerStatus() = call.told("f-2").lastOrNull()?.optString("status")
            call.until(7000) { providerStatus() == "needs_approval" }
            val approval = call.events.first { it.optString("type") == "tool_approval" }
            val requestId = approval.getString("request_id")
            fun outageReceipt(event: JSONObject) = event.optString("type") == "tool_receipt" &&
                event.optString("request_id") == requestId && event.optString("status") == "hermes_unreachable"
            val logged = withTimeout(5000) {
                call.hermes.down = true
                call.until(5000) { call.events.any(::outageReceipt) }
                // The tool log can update while the provider writer is still sending the approval.
                approvalWrite.countDown()
                call.until(5000) { providerStatus() == "hermes_unreachable" }
                call.events.last(::outageReceipt)
            }
            assertTrue(logged.getBoolean("log_only"))
            val cards = pendingCallToolApprovals(emptyList(), approval)
            assertEquals("the card stays", cards, pendingCallToolApprovals(cards, logged))
        } finally {
            approvalWrite.countDown()
            call.close()
        }
    }

    // Device round 1, item 3: a lost answer that the resend brings back within the settle time is no news: only the result is said.
    @Test(timeout = 15000) fun aLossOverBeforeItsStateWouldBeSaidIsNotSaid() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, n ->
                if (n == 1) MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                else call.hermes.ok(fixture("invoke_completed").put("request_id", body.getString("request_id")))
            }
            call.start()
            call.model("f-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("f-1").any { it.optString("status") == "completed" } }
            delay(700)
            assertEquals(listOf("completed"), call.told("f-1").map { it.getString("status") })
        } finally { call.close() }
    }

    // Hermes is out of reach for 2.5 s (every request loses its connection, the updates poll too), longer than a lost state waits (1.5 s).
    // Follow-up 16: it was 1.2 s, which only outlasted the settle while a retry slept out its backoff; with retries going again as the link
    // returns (device round 4, D1) a 1.2 s outage is never told, as LINK-121 (b) means.
    @Test(timeout = 15000) fun aLostAnswerIsAStateThenTheSameRequestIdBringsTheResultOnce() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.hermes.down = true
            call.model("f-1", "notes_search", json("query" to "groceries"))
            delay(2500)
            call.hermes.down = false
            call.until { call.told("f-1").size >= 2 }
            delay(300)
            assertEquals(listOf("hermes_unreachable", "completed"), call.told("f-1").map { it.getString("status") })
            val lost = call.told("f-1").first()
            assertEquals("connection_lost", lost.getString("detail"));assertTrue(lost.getBoolean("retry_safe"));assertTrue(lost.getBoolean("will_update"))
            val sent = call.hermes.bodies("/tools/invoke")
            assertTrue(sent.size >= 2);assertEquals("The resend is the same request", 1, sent.map { it.getString("request_id") }.toSet().size)
            timelineSafe(call)
            assertTrue("The tool window hears the link state", call.events.any { it.optString("type") == "tool_receipt" && it.optString("status") == "hermes_unreachable" })
            val link = call.events.filter { it.optString("type") == "hermes_link" }.map { it.getBoolean("reachable") }
            // An updates poll already in flight when Hermes went away may answer first, so the last two say it.
            assertEquals("The card and chip say Can't reach Hermes, then stop once it answers", listOf(false, true), link.takeLast(2))
        } finally { call.close() }
    }

    // INT-121 follow-up 14 (Root's rule): after an outage the owner heard ("can't reach Hermes"), the link's return is one spoken turn per
    // frame at most. A frame of Hermes reads that Hermes answered "running"; at 2 s Hermes is out of reach (the updates poll loses its
    // connection), the lost link is told, and at 8 s Hermes is back: the call reads every receipt again (recovered). [done] read again as
    // completed; [byUpdates]: their results come in the updates page that brings the link back. The spoken releases from the return on.
    private suspend fun turnsAtReturn(ids: List<String>, done: Set<String> = emptySet(), byUpdates: Boolean = false): List<List<String>> {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
            call.hermes.status = { rid -> fixture(if (done.any { call.requestId(it) == rid }) "invoke_completed" else "invoke_running").put("request_id", rid) }
            call.start()
            val (socket, listener) = call.sessions.last()
            val asked = System.currentTimeMillis()
            val calls = JSONArray().apply { for (id in ids) put(json("id" to id, "name" to "notes_search", "args" to json("query" to "synthetic $id"))) }
            listener.onMessage(socket, json("toolCall" to json("functionCalls" to calls)).toString())
            delay((asked + 2_000 - System.currentTimeMillis()).coerceAtLeast(0))
            call.hermes.down = true
            call.until(6_000) { call.prompts().any { it.getJSONObject("response").optString("status") in setOf("lost_result", "hermes_unreachable") } }
            delay((asked + 8_000 - System.currentTimeMillis()).coerceAtLeast(0))
            val before = call.toolResponses().size
            if (byUpdates) for (id in done) {
                val completed = fixture("updates_page").getJSONArray("events").getJSONObject(2).put("request_id", call.requestId(id))
                call.hermes.pages += JSONObject(fixture("updates_page").toString()).put("events", JSONArray().put(completed)).put("closed", false)
            }
            val linkEvents = call.events.size
            call.hermes.down = false
            // From the link's return (the updates poll backs off, so it comes 1.7-2.0 s after Hermes), past the return's gather.
            call.until(6_000) { call.events.drop(linkEvents).any { it.optString("type") == "hermes_link" && it.optBoolean("reachable") } }
            delay(CALL_NOTICE_MS + 1_500)
            return call.toolResponses().drop(before).filter { rows -> rows.any { it.optString("scheduling") == "WHEN_IDLE" } }
                .map { rows -> rows.map { "${it.getString("id")}:${it.getJSONObject("response").optString("status")}" }.sorted() }
        } finally { call.close() }
    }

    // Follow-up 14 (i): a frame of three reads still running at the return is one spoken turn, "still running" for all three.
    @Test(timeout = 40000) fun afterAToldOutageAFrameStillRunningIsOneTurnAtTheReturn() = runBlocking {
        assertEquals(listOf(listOf("a:still_running", "b:still_running", "c:still_running")), turnsAtReturn(listOf("a", "b", "c")))
    }

    // Follow-up 14 (ii): a's result is in at the return, read again or in the updates page that brings the link back: one spoken turn, a's
    // result with "still running" for the others, and no "still running" for a before its result.
    @Test(timeout = 60000) fun afterAToldOutageAResultInAtTheReturnAnswersWithItsFrameInOneTurn() = runBlocking {
        val turns = listOf(false, true).associateWith { byUpdates -> turnsAtReturn(listOf("a", "b", "c"), done = setOf("a"), byUpdates = byUpdates) }
        val one = listOf(listOf("a:completed", "b:still_running", "c:still_running"))
        assertEquals(mapOf(false to one, true to one), turns)
    }

    // Follow-up 14 (iii): a single call behaves as a frame of three: one spoken turn, "still running".
    @Test(timeout = 40000) fun afterAToldOutageASingleCallIsOneTurnAtTheReturn() = runBlocking {
        assertEquals(listOf(listOf("a:still_running")), turnsAtReturn(listOf("a")))
    }

    // LINK-121-CAUSE wiring: a lost link's tool receipt carries its cause, as the plugin's category, to the call's timeline when this call's
    // context says its plugin keeps it, and not without it (an older plugin would refuse the whole event batch).
    @Test(timeout = 30000) fun aLostLinksReceiptCarriesItsCauseToTheTimelineOnlyWhenThePluginKeepsIt() = runBlocking {
        for (keeps in listOf(true, false)) {
            val call = Call(v3().apply { getJSONObject("call_capabilities").put("tool_receipt_cause", keeps) })
            try {
                call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
                call.start()
                call.model("f-1", "notes_search", json("query" to "groceries"))
                call.until { call.told("f-1").isNotEmpty() }
                call.hermes.down = true
                fun lost() = call.events.lastOrNull { it.optString("type") == "tool_receipt" && it.optString("status") in setOf("hermes_unreachable", "lost_result") }
                call.until(10_000) { lost() != null }
                val receipt = lost()!!
                assertTrue("the engine's receipt names what lost the link: $receipt", receipt.optString("cause_class").isNotBlank())
                val timeline = callTimelineReceipt(receipt, call.voice)!!
                if (keeps) assertEquals(timelineCause(receipt.getString("cause_class")), timeline.getString("cause_class"))
                else assertFalse("sent to a plugin that does not keep it: $timeline", timeline.has("cause_class"))
            } finally { call.hermes.down = false;call.close() }
        }
    }

    // Device round 4, F1: after a 3-minute outage the link came back only when the first request answered, an updates poll Hermes held for
    // its full 20 s wait ("Lost Hermes" stayed 22.7 s). While the link is lost, a short no-wait read finds its return: within about 2-3 s of
    // Hermes answering, whatever long wait is in flight.
    @Test(timeout = 30000) fun theLinksReturnIsFoundByAShortReadWhateverLongWaitIsInFlight() = runBlocking {
        val call = Call(v3())
        val hold = java.util.concurrent.CountDownLatch(1)
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_running").put("request_id", body.getString("request_id"))) }
            call.start()
            call.model("f-1", "notes_search", json("query" to "groceries"))
            call.until { call.told("f-1").isNotEmpty() }
            call.hermes.down = true
            call.until(10_000) { call.events.any { it.optString("type") == "hermes_link" && !it.optBoolean("reachable", true) } }
            call.hermes.updatesHold = hold
            val back = call.events.size
            val since = System.currentTimeMillis()
            call.hermes.down = false
            call.until(8_000) { call.events.drop(back).any { it.optString("type") == "hermes_link" && it.optBoolean("reachable") } }
            val took = System.currentTimeMillis() - since
            assertTrue("the link came back $took ms after Hermes answered", took < 3_500)
        } finally { hold.countDown();call.close() }
    }

    // 28 Dec, live: the network was away for five seconds, the call went on, and its chat's stream never came back: "Lost Hermes" stood until the call ended.
    @Test(timeout = 30000) fun theChatsStreamIsAskedForAgainWhileTheCallsOwnLineStands() = runBlocking {
        val call = Call(v3())
        fun asked() = call.hermes.paths().count { it.endsWith("/gateway-ticket") }
        fun warnings() = call.events.count { it.optString("message") == CALL_LOST_HERMES }
        try {
            call.start()
            call.model("w-1", "hermes_work", json("text" to "Write a synthetic note"))
            call.until { call.hermes.bodies("/handover").isNotEmpty() }
            // This Hermes hands out no ticket, so every try fails while all else answers.
            val job = fixture("updates_page").getJSONArray("events").getJSONObject(3).put("status", "working").put("will_continue", true)
            call.hermes.pages += JSONObject().put("call_id", "call").put("events", JSONArray().put(job)).put("next_after", 4).put("reset", false).put("closed", false)
            call.until(3_000) { asked() >= 1 }
            assertTrue("one failed try is no loss yet", warnings() == 0)
            val first = asked()
            call.until(8_000) { asked() > first * 2 && warnings() == 1 }
            assertTrue("the call itself never lost Hermes", call.events.none { it.optString("type") == "hermes_link" && !it.optBoolean("reachable", true) })
        } finally { call.close() }
    }

    // REVIEW-E7 P3-1 (the review's proofF): only the updates poll fails, at once, while Hermes answers everything else. While the link is lost
    // only the probe tries; each return wakes the poll once, which loses the link again at once; the probe's backoff goes on across those
    // quick losses (LINK_FLAP_MS), so the returns, and the poll with them, come at the backoff's pace (0.5, 1, 2, 2 s): both within the 5
    // tries such a backoff makes in 6 s, and the poll goes at most once per probe (E7: 11 probes, 13 polls).
    @Test(timeout = 30000) fun aPollThatKeepsFailingKeepsItsBackoff() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            delay(500)
            val before = call.hermes.paths().size
            call.hermes.updatesLost = 100_000
            delay(6_000)
            val paths = call.hermes.paths().drop(before)
            val probes = paths.count { it.endsWith("/mobile/calls/call") };val polls = paths.count { it.endsWith("/updates") }
            println("P3-1 probes=$probes polls=$polls other=${paths.size - probes - polls}")
            assertTrue("polls within the backoff: $polls", polls in 1..5)
            assertTrue("probes within the backoff: $probes", probes <= 5)
            assertTrue("the poll goes once per return: $polls polls, $probes probes", polls <= probes + 1)
        } finally { call.hermes.updatesLost = 0;call.close() }
    }
}
