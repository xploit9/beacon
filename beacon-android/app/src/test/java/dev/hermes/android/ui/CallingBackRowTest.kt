package dev.hermes.android.ui

import dev.hermes.android.data.ApiFailure
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CallingBackRowTest {
    private fun callback() = JSONObject().put("job_id", "job-1").put("call_id", "call-1")
        .put("conversation_id", "chat-1").put("title", "Drafting a synthetic email")

    @Test fun pendingCallbacksParseSurviveTheCallHistoryCacheAndFailOpenWhenAbsent() {
        val response = JSONObject().put("calls", JSONArray()).put("next", "")
            .put("pending_callbacks", JSONArray().put(callback()))
        val pending = pendingCallbacks(response)
        assertEquals(listOf("job-1"), pending.map { it.jobId })
        assertEquals("Drafting a synthetic email", pending.single().title)
        assertEquals(listOf("job-1"), pendingCallbacks(callHistoryPage(response)).map { it.jobId })
        assertTrue(pendingCallbacks(JSONObject()).isEmpty())
    }

    @Test fun cancelShowsItsOutcomeAndLeavesUnconfirmedRowsRetryable() {
        assertEquals("Calling you back", callbackRowText(CallbackPhase.Idle) { it })
        assertEquals("Cancelling…", callbackRowText(CallbackPhase.Cancelling) { it })
        assertEquals("Cancelled", callbackRowText(CallbackPhase.Cancelled) { it })
        assertEquals("Couldn't cancel", callbackRowText(CallbackPhase.Unconfirmed) { it })
        assertEquals("Couldn't reach Hermes", callbackRowText(CallbackPhase.Unreachable) { it })
        assertEquals("a Hermes error answer is a refusal", CallbackPhase.Unconfirmed,
            callbackFailurePhase(ApiFailure(409, "Callback is no longer pending")))
        assertEquals("a transport failure is unreachable", CallbackPhase.Unreachable,
            callbackFailurePhase(java.io.IOException("offline")))
    }

    @Test fun cancelSaysCancelledOnlyOnHermesAnswerAndNamesARefusalOrAnUnreachableNetwork() {
        val root = listOf(File("src/main/java/dev/hermes/android/ui"), File("app/src/main/java/dev/hermes/android/ui"),
            File("beacon-android/app/src/main/java/dev/hermes/android/ui")).first { it.isDirectory }
        val sourceText = File(root, "CallingBackRow.kt").readText()
        val cancel = sourceText.substringAfter("fun cancel()").substringBefore("val label")
        assertTrue(cancel.indexOf("phase = CallbackPhase.Cancelling") in 0 until cancel.indexOf("client.post("))
        assertTrue(cancel.indexOf("phase = outcome") > cancel.indexOf("client.post("))
        assertTrue(!cancel.contains("phase = CallbackPhase.Cancelled"))
        assertTrue(cancel.contains("catch (failure: Exception) { callbackFailurePhase(failure) }"))
        assertTrue(cancel.contains("if (outcome == CallbackPhase.Unconfirmed) onUnconfirmed(callback.jobId)"))
        assertTrue(sourceText.contains("if (phase == CallbackPhase.Unreachable) \"Retry\" else \"Cancel\""))
        assertTrue(sourceText.contains("CallbackPhase.Unreachable -> \"Couldn't reach Hermes\""))
    }
}
