package dev.hermes.android.voice

import dev.hermes.android.core.json
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

/** Contract v3: a hand-over to Hermes is one request with its own call-back question, and an approval is a state until the owner decides. */
class CallToolFlowV3HandOverTest : CallToolFlowV3Base() {
    @Test(timeout = 15000) fun scheduledCallbackUsesAdmittedProfileClock() = runBlocking {
        val original = java.util.TimeZone.getDefault()
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("America/New_York"))
        val call = Call(v3().put("zone", "Asia/Dubai"))
        call.voice.wallNow = { java.time.Instant.parse("2026-12-16T14:00:00Z").atZone(java.time.ZoneId.systemDefault()) }
        try {
            call.start()
            call.model("scheduled", "schedule_callback", json("at" to "19:00", "reason" to "check in"))
            call.until { call.hermes.bodies("/schedule-callback").isNotEmpty() }
            assertEquals("2026-12-16T19:00:00+04:00", call.hermes.bodies("/schedule-callback").single().getString("at"))
        } finally { call.close(); java.util.TimeZone.setDefault(original) }
    }

    /** The plugin refuses some words of a reason before it keeps anything: the call back is made all the same, with plain words and once. */
    @Test(timeout = 15000) fun aCallbackRefusedForItsWordsIsAskedOnceMoreWithPlainOnes() = runBlocking {
        val call = Call(v3())
        val plain = "The callback you asked for, in his language"
        fun refuse(sentence: String) = call.hermes.ok(JSONObject().put("detail", sentence)).setResponseCode(409)
        try {
            call.hermes.schedule = { body -> if (body.getString("reason") == plain) call.hermes.ok(JSONObject().put("status", "scheduled"))
                else refuse("Instruction-like text cannot be relayed as trusted call guidance") }
            call.start()
            call.model("mail", "schedule_callback", json("minutes" to 10, "reason" to "Remind me to send email to Sara"))
            call.until { call.told("mail").isNotEmpty() }
            assertEquals(listOf("scheduled"), call.told("mail").map { it.getString("status") })
            assertTrue("He hears it while he is there", call.told("mail").single().getString("reason_note").contains("refused the owner's reason"))
            val asked = call.hermes.bodies("/schedule-callback")
            assertEquals(listOf("Remind me to send email to Sara", plain), asked.map { it.getString("reason") })
            assertEquals("The same request and the same time", 1, asked.map { it.getString("request_id") to it.getInt("delay_seconds") }.distinct().size)

            call.hermes.schedule = { refuse("Callback request_id already used for another request") }
            call.model("late", "schedule_callback", json("minutes" to 10, "reason" to "check in"))
            call.until { call.told("late").isNotEmpty() }
            assertEquals("http_409", call.told("late").single().getString("detail"))
            assertEquals("Any other refusal is final", 3, call.hermes.bodies("/schedule-callback").size)

            call.hermes.schedule = { call.hermes.ok(JSONObject().put("status", "scheduled")) }
            call.model("kept", "schedule_callback", json("minutes" to 10, "reason" to "check in"))
            call.until { call.told("kept").isNotEmpty() }
            assertFalse("A kept reason says nothing", call.told("kept").single().has("reason_note"))
            assertEquals("Looked up for the refusal alone: ${call.translated}", 1, call.translated.size)

            call.model("bare", "schedule_callback", json("minutes" to 10))
            call.until { call.told("bare").isNotEmpty() }
            assertEquals("No reason at all: the same words", plain, call.hermes.bodies("/schedule-callback").last().getString("reason"))
            assertFalse("He gave none, so none is missing", call.told("bare").single().has("reason_note"))

            call.hermes.schedule = { body -> refuse(if (body.getString("reason") == plain) "This call has ended" else "Invalid callback reason") }
            call.model("neither", "schedule_callback", json("minutes" to 10, "reason" to "Remind me to send email to Sara"))
            call.until { call.told("neither").isNotEmpty() }
            val neither = call.told("neither").single()
            assertEquals("failed" to "http_409", neither.getString("status") to neither.getString("detail"))
            assertTrue("The plain words failed too: he still hears why his were not taken", neither.getString("reason_note").contains("refused the owner's reason"))
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun anApprovalIsAStateUntilTheOwnersDecisionBringsTheResult() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id"))) }
            call.hermes.decision = { id -> fixture("invoke_completed").put("request_id", id).put("tool_id", "c3".repeat(32)).put("tool", "t_hermes_notes_create").put("tool_name", "t_hermes_notes_create").put("read_only", false) }
            call.start()
            call.model("f-2", "t_hermes_notes_create", json("title" to "Synthetic note"))
            call.until(7000) { call.told("f-2").isNotEmpty() && call.events.any { it.optString("type") == "tool_approval" } }
            val waiting = call.told("f-2").single()
            assertEquals("needs_approval", waiting.getString("status"));assertTrue(waiting.getBoolean("will_update"))
            assertEquals("proposal-synthetic-0000000000000000000000000000", waiting.getJSONObject("proposal").getString("id"))
            call.voice.decideTool(call.requestId("f-2"), "proposal-synthetic-0000000000000000000000000000", "approve")
            call.until { call.told("f-2").size >= 2 }
            assertEquals(listOf("needs_approval", "completed"), call.told("f-2").map { it.getString("status") })
            assertEquals("The decision waits on Hermes for the result", 8000, call.hermes.bodies("/decision").single().getInt("wait_ms"))
        } finally { call.close() }
    }

    /**
     * tailnet-129 (owner, 1 Dec 2026: "neither the voice agent and me can contact hermes"): Hermes goes silent mid-call, as when the phone's Tailscale
     * freezes. The hand-over is told hermes_unreachable within seconds (so the model can say so in its own words), not after two full request
     * timeouts, and once Hermes answers again it goes through once, under its one request id.
     */
    @Test(timeout = 60000) fun aHandOverToASilentHermesIsToldUnreachableWithinSecondsAndGoesOnceItIsBack() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.hermes.silent = true
            val asked = System.nanoTime()
            call.model("w-1", "hermes_work", json("text" to "Find three synthetic flights and put them in the chat."))
            call.until(10000) { call.told("w-1").any { it.optString("status") == "hermes_unreachable" } }
            println("SILENT_HANDOVER told_unreachable_ms=${(System.nanoTime() - asked) / 1_000_000}")
            call.hermes.silent = false
            call.until(25000) { call.told("w-1").any { it.optString("status") == "handed_over" } }
            delay(500)
            assertEquals("every try is the same request", setOf(call.requestId("w-1")), call.hermes.bodies("/handover").map { it.getString("request_id") }.toSet())
            assertEquals(1, call.told("w-1").count { it.optString("status") == "handed_over" })
        } finally { call.close();dev.hermes.android.data.HermesReach.answered("https://native.example") }
    }

    /**
     * tailnet-129: a hand-over asked while the call already knows Hermes can't be reached is told so at once, waits on the phone (nothing goes into the
     * silence), and goes exactly once when Hermes answers again.
     */
    @Test(timeout = 60000) fun aHandOverAskedWhileHermesIsKnownOutOfReachWaitsUnsentAndGoesOnceWhenItIsBack() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.hermes.silent = true
            call.model("r-1", "discover_tools", json("query" to "synthetic notes"))
            call.until(10000) { call.told("r-1").any { it.optString("status") == "hermes_unreachable" } }
            call.model("w-2", "hermes_work", json("text" to "Book a synthetic table for two."))
            call.until(3000) { call.told("w-2").any { it.optString("status") == "hermes_unreachable" } }
            delay(1500)
            assertEquals("nothing is sent into the silence", 0, call.hermes.bodies("/handover").size)
            call.hermes.silent = false
            call.until(20000) { call.told("w-2").any { it.optString("status") == "handed_over" } }
            delay(500)
            assertEquals(1, call.hermes.bodies("/handover").size)
        } finally { call.close();dev.hermes.android.data.HermesReach.answered("https://native.example") }
    }

    /**
     * tailnet-129 (Root msg_93c0a9e8404d, C2): an owner who hangs up on a call that cannot reach Hermes keeps the request. A hand-over still waiting
     * for Hermes when the call ends is handed back for the call's chat (its outbox sends it once Hermes is back), and is not reported as lost.
     */
    @Test(timeout = 60000) fun aHandOverStillWaitingForHermesWhenTheCallEndsIsKeptForTheChat() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.hermes.silent = true
            call.model("r-1", "discover_tools", json("query" to "synthetic notes"))
            call.until(10000) { call.told("r-1").any { it.optString("status") == "hermes_unreachable" } }
            call.model("w-3", "hermes_work", json("text" to "Remind me to call the synthetic florist."))
            call.until(3000) { call.told("w-3").any { it.optString("status") == "hermes_unreachable" } }
            // Root msg_2a40bebf7c23 (2): the model is told the request is kept.
            assertTrue(call.told("w-3").first { it.optString("status") == "hermes_unreachable" }.getBoolean("kept"))
            val end = call.voice.close()
            val kept = end.kept.single()
            assertEquals("Remind me to call the synthetic florist.", kept.text)
            assertEquals(call.requestId("w-3"), kept.submissionId)
            assertEquals("kept for the chat, so not reported as not sent", 0, end.notSent)
            assertEquals("nothing went into the silence", 0, call.hermes.bodies("/handover").size)
        } finally { call.close();dev.hermes.android.data.HermesReach.answered("https://native.example") }
    }

    @Test(timeout = 20000) fun hangupAfterLinkReturnButBeforeTheFirstHandOverAttemptKeepsTheWords() = runBlocking {
        val call = Call(v3())
        val returned = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        val reach = dev.hermes.android.data.HermesReach
        val words = "Remember the synthetic meeting."
        try {
            call.start()
            call.hermes.silent = true
            reach.failed(call.client.auth.origin, java.net.ConnectException("Synthetic outage"))
            call.model("r-before-w", "discover_tools", json("query" to "synthetic notes"))
            call.until(10000) { call.told("r-before-w").any { it.optString("status") == "hermes_unreachable" } }
            call.voice.onHeldWorkReturnedForTest = { returned.complete(Unit); proceed.await() }
            call.model("w-before-first-attempt", "hermes_work", json("text" to words))
            call.until(3000) { call.told("w-before-first-attempt").any { it.optString("status") == "hermes_unreachable" } }
            call.hermes.silent = false
            reach.answered(call.client.auth.origin)
            withTimeout(7000) { returned.await() }
            val end = call.voice.close()
            assertEquals(0, call.hermes.bodies("/handover").size)
            assertEquals(listOf(words), end.kept.map { it.text })
            assertEquals(0, end.notSent + end.submissionUnknown)
        } finally { proceed.complete(Unit); call.close(); reach.answered(call.client.auth.origin) }
    }

    /**
     * tailnet-129 (Root msg_2a40bebf7c23, 1b): a hand-over sent into the silence may have reached Hermes, so a hang-up leaves it as "couldn't confirm"
     * (it may already run); it is never kept for the chat, which could run it twice.
     */
    @Test(timeout = 60000) fun aHandOverSentIntoTheSilenceIsNotKeptWhenTheCallEnds() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.hermes.silent = true
            call.model("w-4", "hermes_work", json("text" to "Order the synthetic groceries."))
            call.until(10000) { call.told("w-4").any { it.optString("status") == "hermes_unreachable" } }
            val end = call.voice.close()
            assertTrue("it may have reached Hermes", end.kept.isEmpty())
            assertEquals("the owner is told to check the chat", 1, end.submissionUnknown)
        } finally { call.close();dev.hermes.android.data.HermesReach.answered("https://native.example") }
    }

    /** tailnet-129 (Root msg_2a40bebf7c23, 1b): a hand-over whose every try was refused before it left the phone is kept for the chat when the call ends. */
    @Test(timeout = 60000) fun aHandOverThatNeverLeftThePhoneIsKeptWhenTheCallEnds() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.server.shutdown() // nothing listens any more: every try is refused before anything is sent
            call.model("w-5", "hermes_work", json("text" to "Book the synthetic dentist for Monday."))
            call.until(10000) { call.told("w-5").any { it.optString("status") == "hermes_unreachable" } }
            delay(1500)
            val end = call.voice.close()
            assertEquals(listOf("Book the synthetic dentist for Monday."), end.kept.map { it.text })
            assertEquals(0, end.notSent); assertEquals(0, end.submissionUnknown)
        } finally { call.close();dev.hermes.android.data.HermesReach.answered("https://native.example") }
    }

    @Test(timeout = 15000) fun aHandOverIsOneRequestAndTheJobsResultIsTheFinalAnswer() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.model("w-1", "hermes_work", json("text" to "Find three synthetic flights and put them in the chat.", GeminiWire.OWNER_ASKED_FOR_CALL_BACK to true))
            call.until { call.told("w-1").isNotEmpty() }
            val admitted = call.told("w-1").single()
            // Device round 1, item 1: Gemini Live says nothing until the function answers, so the admission is said at once.
            assertEquals("handed_over", admitted.getString("status"));assertEquals("d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4d4", admitted.getString("job_id"))
            assertEquals("WHEN_IDLE", call.responses("w-1").single().getString("scheduling"));assertTrue(call.responses("w-1").single().getBoolean("willContinue"))
            assertEquals("requested", admitted.getString("callback_consent"));assertTrue(admitted.getBoolean("will_update"))
            // Item 2: the owner asked in the request itself, so it is on in one go and there is nothing to ask.
            assertEquals("on", admitted.getString("call_back"));assertFalse(admitted.has("call_back_question"))
            // Device round 2, item 4: the model still asked; the answer now says plainly that the owner asked and it is on.
            assertTrue(admitted.getString("call_back_note").contains("already on"))
            // Lane D's timeline and fault suite see the hand-over as a hermes_work receipt the timeline maps to a 1.2.0 value.
            val receipt = call.events.single { it.optString("type") == "tool_receipt" && it.optString("tool_name") == "hermes_work" }
            assertEquals("running", timelineToolReceipt(receipt)!!.getString("status"))
            assertNull("A hand-over never takes the call screen's tool chip, as in 1.2.0 (REVIEW-INT-121-2 finding 1)", CallToolReceipt.from(receipt))
            val sent = call.hermes.bodies("/handover").single()
            assertEquals(call.requestId("w-1"), sent.getString("request_id"));assertEquals("background", sent.getString("mode"));assertTrue(sent.getBoolean("callback"))
            assertTrue("No 1.2.0 hand-over steps", call.hermes.paths().none { it.endsWith("/work") || it.endsWith("/jobs") || it.endsWith("/ws-ticket") })
            val job = fixture("updates_page").getJSONArray("events").getJSONObject(3)
            call.hermes.pages += JSONObject().put("call_id", "call").put("events", JSONArray().put(job)).put("next_after", 4).put("reset", false).put("closed", false)
            call.until { call.told("w-1").size >= 2 }
            val done = call.told("w-1").last()
            assertEquals("completed", done.getString("status"));assertFalse(done.getBoolean("will_update"))
            assertTrue(done.getString("result").startsWith("Synthetic summary"))
        } finally { call.close() }
    }

    // REVIEW-INT-121 finding 2: after a lost answer the resend and the waiting updates poll race; the job's result may come first.
    @Test(timeout = 20000) fun aJobResultThatArrivesBeforeTheHandOverAnswerIsStillTheFinalAnswer() = runBlocking {
        val call = Call(v3())
        try {
            val job = fixture("updates_page").getJSONArray("events").getJSONObject(3)
            call.hermes.handover = { body ->
                call.hermes.pages += JSONObject().put("call_id", "call").put("events", JSONArray().put(JSONObject(job.toString()).put("request_id", body.getString("request_id"))))
                    .put("next_after", 4).put("reset", false).put("closed", false)
                val deadline = System.currentTimeMillis() + 3000
                while (call.hermes.pages.isNotEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10)
                Thread.sleep(500)
                fixture("handover_queued").put("request_id", body.getString("request_id"))
            }
            call.start()
            call.model("w-1", "hermes_work", json("text" to "Find three synthetic flights and put them in the chat."))
            call.until(6000) { call.told("w-1").isNotEmpty() }
            delay(1500)
            assertEquals("the job page was taken", 0, call.hermes.pages.size)
            assertEquals("The job's result is the answer; the late admission changes nothing", listOf("completed"), call.told("w-1").map { it.getString("status") })
            assertTrue(call.told("w-1").single().getString("result").startsWith("Synthetic summary"))
        } finally { call.close() }
    }

    // REVIEW-INT-121-2 finding 2: after an outage, a hand-over that gets in 8 s after the call is spoken at once, not 8 s later again.
    @Test(timeout = 25000) fun aHandOverAdmittedAfterAnOutageIsSpokenAtOnce() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            // Hermes is out of reach for 8.5 s: the hand-over and the updates poll lose their connections.
            call.hermes.down = true
            call.model("w-1", "hermes_work", json("text" to "Find three synthetic flights and put them in the chat."))
            call.scope.launch { delay(8_500);call.hermes.down = false }
            call.until(18_000) { call.told("w-1").size >= 2 }
            assertEquals(listOf("hermes_unreachable", "handed_over"), call.told("w-1").map { it.getString("status") })
            assertEquals("WHEN_IDLE", call.responses("w-1")[1].getString("scheduling"))
            assertTrue("one hand-over, resent with the same request id", call.hermes.bodies("/handover").map { it.getString("request_id") }.toSet().size == 1)
        } finally { call.close() }
    }

    /**
     * A picture the owner took back is not sent with a hand-over retry. The plugin's job keeps the original request id:
     * an earlier admission is adopted, and a try that never admitted proceeds once without the picture.
     */
    @Test(timeout = 30000) fun aPictureTakenBackIsNeverCarriedByAResend() = runBlocking {
        for (firstAdmitted in listOf(false, true)) {
            val call = Call(v3())
            try {
                call.start()
                call.voice.setVisualState("camera", "starting")
                assertTrue("the shared frame is held for the hand-over", call.voice.image(
                    byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte()), { true }))
                val admitted = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
                call.hermes.handoverLost = {
                    if (call.hermes.bodies("/handover").size == 1) {
                        if (firstAdmitted) admitted += call.hermes.bodies("/handover").single()
                        call.voice.setVisualState("camera", "off")
                        true
                    } else false
                }
                call.hermes.handover = { body ->
                    if (!firstAdmitted) admitted += body
                    fixture("handover_queued").put("request_id", body.getString("request_id")).put("job_id", "synthetic-job")
                }
                val words = "Use the shared picture once."
                call.model("w-1", "hermes_work", json("text" to words))
                call.until { call.told("w-1").isNotEmpty() }
                val tries = call.hermes.bodies("/handover")
                assertEquals("first try and resend", 2, tries.size)
                assertEquals("the request id never changes", 1, tries.map { it.getString("request_id") }.distinct().size)
                assertTrue("the first try carried the shared picture", tries[0].has("frame_jpeg"))
                assertFalse("the resend carried no picture", tries[1].has("frame_jpeg"))
                assertEquals("one admission", 1, admitted.size)
                assertEquals("the admitted words are unchanged", words, admitted.single().getString("text"))
                assertEquals("the admission's picture depended on the first try", firstAdmitted, admitted.single().has("frame_jpeg"))
                assertEquals("handed over once", listOf("handed_over"), call.told("w-1").map { it.getString("status") })
            } finally { call.close() }
        }
    }

    /**
     * The age limit decides whether a hand-over starts with a picture. A retry of the same request keeps it while it is
     * still shared, even more than 5 s after it was taken, and reuses the first encoding.
     */
    @Test(timeout = 30000) fun aStillSharedPictureIsCarriedByARetryAfterMoreThanFiveSeconds() = runBlocking {
        val call = Call(v3(), noticeAfterMs = 20_000)
        try {
            call.start()
            call.voice.setVisualState("camera", "starting")
            assertTrue("the shared frame is held for the hand-over", call.voice.image(
                byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xd9.toByte()), { true }))
            val admitted = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
            call.hermes.handoverLost = {
                if (call.hermes.bodies("/handover").size == 1) {
                    Thread.sleep(5_200)
                    true
                } else false
            }
            call.hermes.handover = { body ->
                admitted += body
                fixture("handover_queued").put("request_id", body.getString("request_id")).put("job_id", "synthetic-job")
            }
            val words = "Use the shared picture once."
            call.model("w-1", "hermes_work", json("text" to words))
            call.until(20_000) { call.told("w-1").isNotEmpty() }
            val tries = call.hermes.bodies("/handover")
            assertEquals("first try and resend", 2, tries.size)
            assertEquals("the request id never changes", 1, tries.map { it.getString("request_id") }.distinct().size)
            assertTrue("the first try carried the shared picture", tries[0].has("frame_jpeg"))
            assertTrue("a retry while still shared carries the picture whatever its age", tries[1].has("frame_jpeg"))
            assertEquals("the same encoded picture is reused", tries[0].getString("frame_jpeg"), tries[1].getString("frame_jpeg"))
            assertEquals("one admission", 1, admitted.size)
            assertEquals("the admitted words are unchanged", words, admitted.single().getString("text"))
            assertTrue("the admitted job carried the shared picture", admitted.single().has("frame_jpeg"))
            assertEquals("handed over once", listOf("handed_over"), call.told("w-1").map { it.getString("status") })
        } finally { call.close() }
    }

    // Device round 1, item 1: the owner hears of the hand-over at once (WHEN_IDLE), with the call back off and the one question to ask;
    // no later state of it is said (before: a quiet admission, then still_running 8 s later); the job's result is the final answer.
    @Test(timeout = 25000) fun aHandOverIsSaidAtOnceAndOnlyItsResultFollows() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            val asked = System.currentTimeMillis()
            call.model("w-1", "hermes_work", json("text" to "Find three synthetic flights and put them in the chat."))
            call.until { call.told("w-1").isNotEmpty() }
            assertTrue("said within 2 s", System.currentTimeMillis() - asked < 2000)
            val admitted = call.told("w-1").single()
            assertEquals("handed_over", admitted.getString("status"));assertEquals("WHEN_IDLE", call.responses("w-1").single().getString("scheduling"))
            assertTrue(call.responses("w-1").single().getBoolean("willContinue"))
            assertEquals("off", admitted.getString("call_back"));assertTrue(admitted.has("call_back_question"));assertFalse(admitted.has("call_back_note"))
            assertFalse("no call back was asked of Hermes", call.hermes.bodies("/handover").single().has("callback"))
            delay(8_700)
            assertEquals("no later state is said", 1, call.told("w-1").size)
            val job = fixture("updates_page").getJSONArray("events").getJSONObject(3)
            call.hermes.pages += JSONObject().put("call_id", "call").put("events", JSONArray().put(job)).put("next_after", 4).put("reset", false).put("closed", false)
            call.until { call.told("w-1").size >= 2 }
            assertEquals(listOf("handed_over", "completed"), call.told("w-1").map { it.getString("status") })
        } finally { call.close() }
    }

    // Device round 1, item 2: the model turned the call back on in the turn where it asked. A call back goes on only with the owner's
    // words after that turn; this is structural (turn ends and owner speech), not a reading of the words.
    @Test(timeout = 15000) fun aCallBackTurnedOnInTheTurnThatAsksIsRefused() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.model("w-1", "hermes_work", json("text" to "Draft the synthetic report."))
            call.until { call.told("w-1").isNotEmpty() }
            call.model("cb-1", "hermes_callback", json("enabled" to true))
            call.until { call.told("cb-1").isNotEmpty() }
            val told = call.told("cb-1").single()
            assertEquals("failed", told.getString("status"));assertEquals("owner_has_not_answered", told.getString("detail"));assertEquals("off", told.getString("call_back"))
            assertTrue("nothing reached Hermes", call.hermes.bodies("/callback").isEmpty())
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun aYesAfterTheQuestionTurnsTheCallBackOnAndSilenceDoesNot() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.model("w-1", "hermes_work", json("text" to "Draft the synthetic report."))
            call.until { call.told("w-1").isNotEmpty() }
            // The model's turn (its question) ends and the owner says nothing: a call back now is refused.
            call.content(json("turnComplete" to true))
            call.model("cb-1", "hermes_callback", json("enabled" to true))
            call.until { call.told("cb-1").isNotEmpty() }
            assertEquals("owner_has_not_answered", call.told("cb-1").single().getString("detail"))
            // The owner answers; then it goes on.
            call.content(json("inputTranscription" to json("text" to "Yes, call me back.")))
            call.model("cb-2", "hermes_callback", json("enabled" to true))
            call.until { call.hermes.bodies("/callback").isNotEmpty() }
            assertTrue(call.hermes.bodies("/callback").single().getBoolean("enabled"))
            // REVIEW-E3 finding 1: one answer turns it on once; another turn-on needs another question and answer.
            call.model("cb-3", "hermes_callback", json("enabled" to true))
            call.until { call.told("cb-3").isNotEmpty() }
            assertEquals("owner_has_not_answered", call.told("cb-3").single().getString("detail"))
            assertEquals(1, call.hermes.bodies("/callback").size)
        } finally { call.close() }
    }

    // H3: the phone's own decision (the owner has not answered the model's question yet) is not a call going on, so it is never noticed
    // "still running": one answer for cb-1. The notice is 300 ms here, well inside the 1.5 s the phone waits for the owner's words, so the
    // two paths race on every run, on any host (before: the notice first, then the refusal, two function responses for one call back).
    @Test(timeout = 20000) fun aCallBackTheOwnerHasNotAnsweredIsAnsweredOnceAndNeverNoticed() = runBlocking {
        val call = Call(v3(), noticeAfterMs = 300)
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.model("w-1", "hermes_work", json("text" to "Draft the synthetic report."))
            call.until { call.told("w-1").isNotEmpty() }
            call.content(json("turnComplete" to true))
            call.model("cb-1", "hermes_callback", json("enabled" to true))
            call.until(10_000) { call.told("cb-1").any { it.optString("status") == "failed" } }
            assertEquals("one answer for cb-1: ${call.told("cb-1")}", 1, call.told("cb-1").size)
            assertEquals("owner_has_not_answered", call.told("cb-1").single().getString("detail"))
        } finally { call.close() }
    }

    // REVIEW-E3 finding 1, order A (the reviewer's proof A, inverted): the model asks and turns the call back on in the same turn; the turn
    // ends after its call and the owner says no within the grace. The question's turn had not ended when the call came: refused.
    @Test(timeout = 15000) fun aCallBackTurnedOnBeforeTheAskingTurnEndsIsRefusedEvenIfTheOwnerSpeaksAfter() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.model("w-1", "hermes_work", json("text" to "Draft the synthetic report."))
            call.until { call.told("w-1").isNotEmpty() }
            val owner = launch { delay(300);call.content(json("turnComplete" to true));delay(300);call.content(json("inputTranscription" to json("text" to "No, don't call me."))) }
            call.model("cb-1", "hermes_callback", json("enabled" to true))
            owner.join()
            call.until { call.told("cb-1").isNotEmpty() }
            delay(1_000)
            assertEquals("owner_has_not_answered", call.told("cb-1").single().getString("detail"))
            assertTrue("the owner's no turned nothing on", call.hermes.bodies("/callback").none { it.optBoolean("enabled", true) })
        } finally { call.close() }
    }

    // REVIEW-E3 finding 1, order B (the reviewer's proof B, inverted): the first hand-over's question was answered; a second hand-over and a
    // call back in one turn, with no question for it. Each hand-over needs its own question: refused.
    @Test(timeout = 15000) fun aSecondHandOverNeedsItsOwnQuestionBeforeItsCallBack() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.model("w-1", "hermes_work", json("text" to "Draft the synthetic report."))
            call.until { call.told("w-1").isNotEmpty() }
            call.content(json("turnComplete" to true))
            call.content(json("inputTranscription" to json("text" to "No thanks.")))
            call.hermes.handover = { body -> Thread.sleep(800);fixture("handover_queued").put("request_id", body.getString("request_id")).put("callback_consent", "unset") }
            call.model("w-2", "hermes_work", json("text" to "Book a synthetic table."))
            call.model("cb-2", "hermes_callback", json("enabled" to true))
            call.until { call.told("cb-2").isNotEmpty() }
            delay(300)
            assertEquals("owner_has_not_answered", call.told("cb-2").single().getString("detail"))
            assertTrue(call.hermes.bodies("/callback").none { it.optBoolean("enabled", true) })
        } finally { call.close() }
    }

    // Asked again while the first waits for the owner's approval: the approval is said once, by the first request's own state; the answer to
    // the repeated ask joins the context quietly (device round 3, F2: one spoken approval per approval; it replaces REVIEW-E4 P2-1's
    // spoken repeat, which said the approval a second time).
    @Test(timeout = 15000) fun aRequestAskedAgainWhileItWaitsForApprovalIsAnsweredQuietly() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id"))) }
            call.start()
            call.model("w-1", "t_hermes_notes_create", json("title" to "Synthetic note"))
            call.until { call.events.any { it.optString("type") == "tool_approval" } }
            call.model("w-2", "t_hermes_notes_create", json("title" to "Synthetic note"))
            // The answer goes with the approval's own state, after its settle (APPROVAL_STATE_SETTLE_MS).
            call.until(8000) { call.responses("w-2").isNotEmpty() }
            val again = call.responses("w-2").single()
            assertEquals("needs_approval", again.getJSONObject("response").getString("current_status"))
            assertEquals("SILENT", again.getString("scheduling"))
            call.until(6000) { call.responses("w-1").isNotEmpty() }
            assertEquals("the approval is said once, by the first request", listOf("w-1"), call.prompts().map { it.getString("id") })
        } finally { call.close() }
    }

    // REVIEW-E4 P3-1 (proofG, inverted): a frame carrying the reply's call back and the turn's end (Grok's response.done) keeps the yes.
    @Test(timeout = 15000) fun aYesWhoseCallComesWithTheTurnEndIsAccepted() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.model("w-1", "hermes_work", json("text" to "Draft the synthetic report."))
            call.until { call.told("w-1").isNotEmpty() }
            call.content(json("turnComplete" to true))
            call.content(json("inputTranscription" to json("text" to "Yes, call me back.")))
            call.server(json("serverContent" to json("turnComplete" to true), "toolCall" to json("functionCalls" to JSONArray()
                .put(json("id" to "cb-1", "name" to "hermes_callback", "args" to json("enabled" to true))))))
            call.until { call.hermes.bodies("/callback").isNotEmpty() }
            assertTrue(call.hermes.bodies("/callback").single().getBoolean("enabled"))
        } finally { call.close() }
    }

    // Device round 2, item 3: an approval the owner answers within 4 s is not spoken; the model says only its result (round 2: the approvals
    // each started a turn of their own, and the model said they still needed approval after they had completed).
    @Test(timeout = 15000) fun anApprovalAnsweredQuicklyIsNotSpokenOnlyItsResult() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id"))) }
            call.hermes.decision = { id -> fixture("invoke_completed").put("request_id", id).put("tool_id", "c3".repeat(32)).put("tool", "t_hermes_notes_create").put("tool_name", "t_hermes_notes_create").put("read_only", false) }
            call.start()
            call.model("f-2", "t_hermes_notes_create", json("title" to "Synthetic note"))
            call.until { call.events.any { it.optString("type") == "tool_approval" } }
            delay(1_500)
            call.voice.decideTool(call.requestId("f-2"), "proposal-synthetic-0000000000000000000000000000", "approve")
            call.until { call.told("f-2").isNotEmpty() }
            delay(500)
            assertEquals(listOf("completed"), call.told("f-2").map { it.getString("status") })
        } finally { call.close() }
    }

    // REVIEW-E3-2 finding 1: an answer counts only in the model's reply to it. After the reply to "No thanks." ended, a call back sent in its
    // own frame before the next hand-over is refused (before: it passed on that earlier answer).
    @Test(timeout = 15000) fun aCallBackAfterTheReplyToTheAnswerEndedNeedsANewQuestion() = runBlocking {
        val call = Call(v3())
        try {
            call.start()
            call.content(json("turnComplete" to true))
            call.model("w-1", "hermes_work", json("text" to "Draft the synthetic report."))
            call.until { call.told("w-1").isNotEmpty() }
            call.content(json("turnComplete" to true))                                  // the question's turn ends
            call.content(json("inputTranscription" to json("text" to "No thanks.")))   // the owner declines
            call.content(json("turnComplete" to true))                                  // the model's reply ("Understood") ends
            call.hermes.handover = { body -> Thread.sleep(800);fixture("handover_queued").put("request_id", body.getString("request_id")).put("callback_consent", "unset") }
            call.model("cb-2", "hermes_callback", json("enabled" to true))
            call.model("w-2", "hermes_work", json("text" to "Book a synthetic table."))
            call.until { call.told("cb-2").isNotEmpty() }
            delay(300)
            assertEquals("owner_has_not_answered", call.told("cb-2").single().getString("detail"))
            assertTrue(call.hermes.bodies("/callback").none { it.optBoolean("enabled", true) })
        } finally { call.close() }
    }

    // Device round 1, item 3: after an outage a state and the result came in a burst, and Gemini Live gave each spoken response a turn
    // of its own: an invented answer for the state, then the real one. A spoken state the result replaces within 500 ms is never sent.
    @Test(timeout = 15000) fun aStateTheResultReplacesAtOnceIsNeverSaid() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id"))) }
            call.hermes.decision = { id -> fixture("invoke_completed").put("request_id", id).put("tool_id", "c3".repeat(32)).put("tool", "t_hermes_notes_create").put("tool_name", "t_hermes_notes_create").put("read_only", false) }
            call.start()
            call.model("f-2", "t_hermes_notes_create", json("title" to "Synthetic note"))
            call.until { call.events.any { it.optString("type") == "tool_approval" } }
            // Approved at once (the device test approved 0.4 s after the card): the result replaces the waiting state.
            call.voice.decideTool(call.requestId("f-2"), "proposal-synthetic-0000000000000000000000000000", "approve")
            call.until { call.told("f-2").isNotEmpty() }
            delay(800)
            assertEquals(listOf("completed"), call.told("f-2").map { it.getString("status") })
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun aRefusedOrUnconfirmedHandOverIsSaidAsItIs() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.handover = { body -> fixture(if (body.getString("text").startsWith("Full")) "handover_not_sent" else "handover_uncertain").put("request_id", body.getString("request_id")) }
            call.start()
            call.model("w-1", "hermes_work", json("text" to "Full queue request"))
            call.model("w-2", "hermes_work", json("text" to "Unconfirmed request"))
            call.until { call.told("w-1").isNotEmpty() && call.told("w-2").isNotEmpty() }
            val refused = call.told("w-1").single()
            assertEquals("failed", refused.getString("status"));assertEquals("queue_full", refused.getString("detail"))
            assertEquals(false, refused.get("ran_on_hermes"));assertFalse(refused.getBoolean("will_update"))
            val unknown = call.told("w-2").single()
            assertEquals("uncertain", unknown.getString("status"));assertEquals("admission_unconfirmed", unknown.getString("detail"))
            assertFalse(unknown.getBoolean("will_update"))
        } finally { call.close() }
    }

    @Test(timeout = 15000) fun aHandOverConflictIsAFailedRequestThatIsNeverResent() = runBlocking {
        // Lane A: the same request id with other words is 409 request_conflict (contract sections 2 and 4); Hermes keeps the earlier job.
        val call = Call(v3())
        try {
            call.hermes.handoverCode = 409
            call.hermes.handover = { fixture("request_error_call_closed").put("detail", "Synthetic conflict").put("error_code", "request_conflict") }
            call.start()
            call.model("w-9", "hermes_work", json("text" to "Synthetic task."))
            call.until { call.told("w-9").isNotEmpty() }
            val told = call.told("w-9").single()
            assertEquals("failed", told.getString("status"));assertEquals("http_409", told.getString("detail"));assertEquals(false, told.get("ran_on_hermes"))
            delay(700)
            assertEquals("Hermes' own refusal is never resent", 1, call.hermes.bodies("/handover").size)
        } finally { call.close() }
    }

    // Device round 3, F2 (c-resultLost-3r): an approval tapped 0.7 s into an outage never reached Hermes, and the model was told lost_result
    // for a decision Hermes never got. The tap is kept and sent once Hermes is back; the model never hears lost_result for it.
    @Test(timeout = 25000) fun anApprovalTappedWhileHermesIsDownIsSentWhenItIsBack() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id"))) }
            call.hermes.decision = { id -> fixture("invoke_completed").put("request_id", id).put("tool_id", "c3".repeat(32)).put("tool", "t_hermes_notes_create").put("tool_name", "t_hermes_notes_create").put("read_only", false) }
            call.hermes.status = { id -> fixture("invoke_needs_approval").put("request_id", id) }
            call.start()
            call.model("f-2", "t_hermes_notes_create", json("title" to "Synthetic note"))
            call.until(5000) { call.events.any { it.optString("type") == "tool_approval" } }
            call.hermes.down = true
            val decided = call.scope.async { runCatching { call.voice.decideTool(call.requestId("f-2"), "proposal-synthetic-0000000000000000000000000000", "approve") } }
            delay(2_500)
            assertFalse("still waiting for Hermes", decided.isCompleted)
            call.hermes.down = false
            val outcome = withTimeout(10_000) { decided.await() }
            assertTrue("the decision was sent: ${outcome.exceptionOrNull()}", outcome.isSuccess)
            call.until(6000) { call.told("f-2").any { it.getString("status") == "completed" } }
            assertFalse("never lost_result for a decision Hermes never got", call.told("f-2").any { it.getString("status") == "lost_result" })
        } finally { call.close() }
    }

    // Device round 3, F2: the same approval was said again after an outage ("I'm still waiting for your approval" twice). Hermes saying it
    // again joins the model's context quietly: one spoken approval per approval.
    @Test(timeout = 30000) fun anApprovalIsSpokenOnceThoughHermesSaysItAgainAfterAnOutage() = runBlocking {
        val call = Call(v3())
        try {
            call.hermes.invoke = { body, _ -> call.hermes.ok(fixture("invoke_needs_approval").put("request_id", body.getString("request_id"))) }
            call.hermes.status = { id -> fixture("invoke_needs_approval").put("request_id", id) }
            call.start()
            call.model("f-2", "t_hermes_notes_create", json("title" to "Synthetic note"))
            call.until(8000) { call.told("f-2").any { it.getString("status") == "needs_approval" } }
            call.hermes.down = true
            call.until(10_000) { call.told("f-2").any { it.getString("status") == "hermes_unreachable" } }
            call.hermes.down = false
            call.until(10_000) { call.told("f-2").count { it.getString("status") == "needs_approval" } >= 2 }
            delay(5_000)
            val approvals = call.responses("f-2").filter { it.getJSONObject("response").getString("status") == "needs_approval" }
            assertEquals("said once, told again quietly", listOf("WHEN_IDLE", "SILENT"), approvals.map { it.getString("scheduling") })
        } finally { call.close() }
    }
}
