package dev.hermes.android

import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.NativeOperationsTest.Fixture
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.NativePromptRefused
import dev.hermes.android.data.NativeRefusal
import dev.hermes.android.data.NativeTurnNotSent
import dev.hermes.android.data.NativeSubmitUnknown
import dev.hermes.android.data.HermesReach
import dev.hermes.android.data.sessionReadOnly
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SendCertaintyTest {
    private val item = QueuedMessage("Synthetic question", id = "phone-copy", state = "unknown",
        submissionId = "send-a", admissionId = "admission-a", afterRowId = "10", sentAt = 1_700_000_000_000)
    private fun row(id: Int, stamp: String = "", admission: String = "") = json(
        "row_id" to id, "role" to "user", "content" to item.text, "platform_message_id" to admission,
        "display_metadata" to json("submission_id" to stamp))

    @Test fun savedSubmissionIdentifiesAnUnknownCopyEvenWhenAnotherSendHasTheSameWords() {
        assertEquals(mapOf(item.id to "12"), submittedRowPairs(listOf(item), listOf(row(11, "other"), row(12, item.submissionId))))
        assertEquals("sent", namedCopy(item, "12").state)
    }

    @Test fun admissionOnStoredUserRowIdentifiesItsSendWithoutDisplayMetadata() {
        val accepted = item.copy(state = "accepted")
        assertEquals(mapOf(item.id to "12"), submittedRowPairs(listOf(accepted),
            listOf(row(11, admission = "other"), row(12, admission = item.admissionId))))
        assertEquals(emptyMap<String, String>(), submittedRowPairs(listOf(accepted), listOf(row(12, "different", item.admissionId))))
    }

    @Test fun conflictingOrDuplicatedUserRowsCannotBeReportedAsAnExactReceipt() {
        assertNull(submissionRowId(listOf(row(11, item.submissionId), row(12, item.submissionId)), item.submissionId))
    }

    @Test fun aRetryAfterRestartPreservesTheOriginalSendTime() {
        val scope = Scope("https://hermes.example.com", "tester", "default", "synthetic-chat")
        val queued = QueuedMessage.decode(item.encode())
        val retried = PendingSend.create(scope, Draft(item.text), queued)
        assertEquals(item.sentAt, PendingSend.decode(scope, retried.encode()).sentAt)
        assertEquals(item.submissionId, retried.submissionId)
    }

    @Test fun aRestoredCopyWithAnUnavailableAnchorStaysAboveLaterMessages() {
        val restored = QueuedMessage.decode(item.copy(afterRowId = "old-anchor").encode())
        val older = Message("11", "assistant", "Earlier", recordedAt = item.sentAt - 1000)
        val later = Message("12", "user", "Later", recordedAt = item.sentAt + 1000)
        val timeline = chatTimelineMessages(listOf(older, later), listOf(restored))
        assertEquals(listOf("11", "queued:${item.id}", "12"), timeline.map { it.id })
        assertEquals(item.sentAt, timeline[1].recordedAt)
    }

    @Test fun aDetachedSendBindsWithoutFetchingTheTranscriptOrEventsBeforeTheWrite() = runBlocking {
        val fixture = Fixture(canonical = true)
        try {
            fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to item.text, "client_request_id" to item.submissionId))
            assertEquals(listOf("session.resume", "prompt.submit"), fixture.methods.filter { it != "client.capabilities" })
            assertEquals(true, fixture.calls.single { it.string("method") == "session.resume" }.getJSONObject("params").getBoolean("omit_messages"))
        } finally { fixture.client.closeNative() }
    }

    @Test fun aReapedRuntimeRefusesTheFirstWriteAndTheSameIdentityIsAdmittedOnAFreshBinding() = runBlocking {
        val fixture = Fixture(canonical = true)
        var refused = false
        fixture.onRpc = { method, _ ->
            if (method == "prompt.submit" && !refused) {
                refused = true
                json("error" to json("code" to 4001, "message" to "session not found"))
            } else null
        }
        try {
            fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to item.text, "client_request_id" to item.submissionId))
            val submissions = fixture.calls.filter { it.string("method") == "prompt.submit" }
            assertEquals(listOf(item.submissionId, item.submissionId), submissions.map { it.getJSONObject("params").string("submission_id") })
            assertEquals(2, fixture.methods.count { it == "session.resume" })
        } finally { fixture.client.closeNative() }
    }

    @Test fun aLostResumeReplyBeforeTheWriteRebindsWithoutLosingThePrompt() = runBlocking {
        val fixture = Fixture(canonical = true)
        var cut = false
        fixture.onRpc = { method, _ ->
            if (method == "session.resume" && !cut) {
                cut = true
                throw java.io.IOException("Synthetic lost resume")
            }
            null
        }
        try {
            fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to item.text, "client_request_id" to item.submissionId))
            assertEquals(2, fixture.methods.count { it == "session.resume" })
            assertEquals(1, fixture.methods.count { it == "prompt.submit" })
        } finally { fixture.client.closeNative() }
    }

    @Test fun aHermesRefusalThatExplicitlyDeclaresNonAdmissionIsNotAnUnknownWrite() = runBlocking {
        val fixture = Fixture(canonical = true)
        fixture.onRpc = { method, _ -> if (method == "prompt.submit") json("error" to json("code" to 4090,
            "message" to "session_busy", "data" to json("admitted" to false))) else null }
        try {
            val error = runCatching { fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to item.text, "client_request_id" to item.submissionId)) }.exceptionOrNull()
            assertEquals(true, error is NativeTurnNotSent)
            assertEquals(1, fixture.methods.count { it == "prompt.submit" })
        } finally { fixture.client.closeNative() }
    }

    @Test fun sessionReadOnlyIsRecognizedThroughItsNativeRefusalForms() {
        assertTrue(sessionReadOnly(NativeRefusal(4001, "session_read_only", "session_id")))
        assertTrue(sessionReadOnly(NativePromptRefused(ApiFailure(4001, "session_read_only"))))
        assertTrue(sessionReadOnly(NativeTurnNotSent("Not sent", NativeRefusal(4001, "session_read_only", "session_id"))))
        assertFalse(sessionReadOnly(ApiFailure(4001, "permission_denied")))
    }

    @Test fun aSessionReadOnlyPromptRefusalIsNeverAnUnknownOutcome() = runBlocking {
        val fixture = Fixture(canonical = true)
        fixture.onRpc = { method, _ -> if (method == "prompt.submit") json("error" to json("code" to 4001,
            "message" to "session_read_only", "data" to json("reason" to "session_read_only", "field" to "session_id"))) else null }
        try {
            val error = runCatching { fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to item.text,
                "client_request_id" to item.submissionId)) }.exceptionOrNull()
            assertTrue("$error", error is NativeRefusal && sessionReadOnly(error))
            assertFalse(sessionReadOnly(java.io.IOException("connect failed")))
            assertEquals(1, fixture.methods.count { it == "prompt.submit" })
        } finally { fixture.client.closeNative() }
    }

    @Test fun reencodingAnOlderPendingRecordCannotInventAReplayKey() {
        val scope = Scope("https://hermes.example.com", "tester", "default", "synthetic-chat")
        val legacy = PendingSend.decode(scope, json("id" to "local-only", "draft" to Draft(item.text).encode()).toString())
        assertEquals(false, PendingSend.decode(scope, legacy.encode()).submissionSaved)
    }

    @Test fun aSilentCanonicalSocketStartsRecoveryWithoutWaitingForTheGenericRpcTimeout() = runBlocking {
        val fixture = Fixture(canonical = true)
        fixture.losePromptWithoutDisconnecting = true
        try {
            val started = System.nanoTime()
            val error = withTimeoutOrNull(5_500) {
                runCatching { fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to item.text, "client_request_id" to item.submissionId)) }.exceptionOrNull()
            }
            val elapsed = (System.nanoTime() - started) / 1_000_000
            assertTrue("no-gate admission settles around four seconds, elapsed=$elapsed, error=$error", elapsed in 3_750..5_500)
            assertEquals(true, error is NativeSubmitUnknown)
            assertEquals(1, fixture.methods.count { it == "prompt.submit" })
            assertEquals(0, fixture.methods.count { it == "ping" })
        } finally { fixture.client.closeNative(); HermesReach.answered(fixture.client.auth.origin) }
    }

    /**
     * REVIEW-DELTA7-129 MUST 1: the admission's 4 s window must not be spent on the kept socket's probe. A probe that answers after 2.5 s and an
     * admission that answers 2 s later fit once the window also allows the check (4 s + NATIVE_KEPT_CHECK_MS); on the old window the send timed out
     * at 4 s and was refused as an unknown outcome although Hermes had it.
     */
    @Test(timeout = 20_000) fun aSlowProbeStillLeavesTheAdmissionItsFullFourSeconds() = runBlocking {
        val fixture = Fixture(canonical = true)
        fixture.answerDelaysMs["ping"] = 2_500
        fixture.answerDelaysMs["prompt.submit"] = 2_000
        val pingAnswered = java.util.concurrent.CountDownLatch(1)
        val statusFailed = java.util.concurrent.CountDownLatch(1)
        fixture.afterRpcAnswer = { if (it == "ping") pingAnswered.countDown() }
        // The independent status path fails after native traffic answers. It cannot invalidate that newer answer.
        fixture.beforeStatusProbeFailure = {
            check(pingAnswered.await(5, java.util.concurrent.TimeUnit.SECONDS))
            statusFailed.countDown()
        }
        try {
            fixture.client.nativeSession("stored-a")
            fixture.client.nativeMarkKept()
            val started = System.nanoTime()
            val result = fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to item.text, "client_request_id" to item.submissionId))
            val elapsed = (System.nanoTime() - started) / 1_000_000
            assertTrue("slow gate and admission each get their own window, elapsed=$elapsed", elapsed in 4_250..6_250)
            assertEquals("the send is admitted normally", "started", result.string("status"))
            assertEquals(true, result.optBoolean("accepted"))
            assertEquals("the probe ran once on the kept socket", 1, fixture.methods.count { it == "ping" })
            assertEquals("one admission", 1, fixture.methods.count { it == "prompt.submit" })
            assertEquals("the independent status path ran and failed", 0L, statusFailed.count)
            assertFalse(fixture.client.auth.origin in HermesReach.origins.value)
        } finally { fixture.client.closeNative(); HermesReach.answered(fixture.client.auth.origin) }
    }

    @Test(timeout = 12_000) fun aSilentKeptGateFinishesBeforeTheAdmissionWindow() = runBlocking {
        val fixture = Fixture(canonical = true)
        try {
            fixture.client.nativeSession("stored-a")
            fixture.client.nativeMarkKept()
            fixture.losePingWithoutDisconnecting = true
            fixture.beforeStatusProbeFailure = {}
            val started = System.nanoTime()
            val result = runCatching { fixture.client.post("/api/chat/start", json("session_id" to "stored-a", "message" to item.text, "client_request_id" to item.submissionId)) }
            val elapsed = (System.nanoTime() - started) / 1_000_000
            assertTrue("a silent gate gets about three seconds, elapsed=$elapsed", elapsed in 2_750..4_500)
            assertEquals(1, fixture.methods.count { it == "ping" })
            assertEquals("the silent socket was replaced before the write", 2, fixture.methods.count { it == "session.resume" })
            assertEquals(1, fixture.methods.count { it == "prompt.submit" })
            assertTrue(result.getOrThrow().optBoolean("accepted"))
        } finally { fixture.client.closeNative(); HermesReach.answered(fixture.client.auth.origin) }
    }
}
