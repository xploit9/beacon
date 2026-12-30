package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.core.string
import dev.hermes.android.data.APP_CONNECTION_ERROR
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.NOT_APPLIED
import dev.hermes.android.data.THAT_MODEL_CHANGED
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * REVIEW-SPEED-CONFIG-S1: the seams the review's three Musts and four Shoulds added, and the source facts no seam can reach. The device run
 * (NativeApprovalMenuUiTest) proves the flows; this pins the decisions and the rules that keep the flows honest.
 */
class SpeedConfigReviewTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull {
        File(it, "src/main/assets/native-locales.json").isFile
    }) { "Run this check from the Beacon app, Android project or repository root." }
    private fun source(path: String) = File(module, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")

    @Test fun aKeptLevelsReadThatBeatsHermesCommitSaysNothing() {
        // R2: the read at the turn's end can land before `_claim_next` commits the kept level, so it decides nothing. The level Hermes runs settles it;
        // a second read, taken once Hermes has published another frame for the chat, is what says the pick did not take; a failed read says nothing.
        assertEquals("the commit can follow the turn's end read", KeptLevel.Coming, keptLevelVerdict("high", "medium", afterHermesFrame = false))
        assertEquals("Hermes' own next frame still runs another level", KeptLevel.Refused, keptLevelVerdict("high", "medium", afterHermesFrame = true))
        assertEquals("a committed pick settles on either read", KeptLevel.Ran, keptLevelVerdict("high", "high", afterHermesFrame = false))
        assertEquals(KeptLevel.Ran, keptLevelVerdict("high", "high", afterHermesFrame = true))
        assertEquals("a read that failed is not a refusal", KeptLevel.Coming, keptLevelVerdict("high", null, afterHermesFrame = true))
        assertEquals(KeptLevel.Coming, keptLevelVerdict("high", "", afterHermesFrame = true))
        // The line a refusal left is about the level the owner picked, and Hermes' own frame naming it ends the line.
        assertTrue(notAppliedEnds("high", "high"))
        assertFalse("another level says nothing about the line", notAppliedEnds("medium", "high"))
        assertFalse("no line, nothing to end", notAppliedEnds("high", ""))
    }

    @Test fun aRefusalReachesTheChipAsTheAppsWords() {
        // M1: a code maps, and transport text never does (it carried a host and port, or a bare revision_conflict).
        assertEquals("This chat changed. Refresh and try again.", pickFailureLine(ApiFailure(409, "revision_conflict")))
        assertEquals("Hermes couldn't do that. Try again.", pickFailureLine(ApiFailure(4001, "not_found")))
        assertEquals(APP_CONNECTION_ERROR, pickFailureLine(java.io.IOException("192.0.2.10:9119 refused")))
        assertEquals(THAT_MODEL_CHANGED, pickFailureLine(ApiFailure(409, THAT_MODEL_CHANGED)))
        // A reason Hermes published reads in the same words; one it published nowhere says only that nothing was applied.
        assertEquals("This chat changed. Refresh and try again.", deferredPickRefusal("revision_conflict"))
        assertEquals(NOT_APPLIED, deferredPickRefusal(""))
        assertEquals("Hermes couldn't do that. Try again.", deferredPickRefusal("reasoning_resolution_failed"))
    }

    @Test fun aFrameThatAlreadyShowsTheKeptPickCopiesNothing() {
        // M2: a running reply sends every frame through here, and every copy re-serializes the whole transcript.
        val shown = json("model" to "kept", "model_provider" to "fixture", "reasoning_effort" to "high")
        assertNull("every field already shows, so nothing is copied", deferredPickFields(shown, "kept", "fixture", "high"))
        assertNull("a pick with no provider named keeps the shown one", deferredPickFields(shown, "kept", "", "high"))
        val moved = requireNotNull(deferredPickFields(shown, "other", "fixture", "high"))
        assertEquals("other", moved.string("model"))
        assertFalse("a field that already matches is left out", moved.has("reasoning_effort"))
        val provider = requireNotNull(deferredPickFields(json("model" to "kept", "model_provider" to "old"), "kept", "fixture", ""))
        assertEquals("a resolved provider replaces the shown one", "fixture", provider.string("model_provider"))
        val level = requireNotNull(deferredPickFields(shown, "", "", "low"))
        assertEquals("low", level.string("reasoning_effort"))
        assertFalse("a level pick copies no model", level.has("model"))
    }

    @Test fun onlyThisPhonesKeptPickIsConfirmed() {
        // S1: Hermes keeps the newest pick in the slot, so a late ask for the model before it must not be confirmed over it.
        assertTrue(askIsThisPhonesPick("kept", "fixture", "kept", "fixture"))
        assertTrue("a pick that named no provider still confirms", askIsThisPhonesPick("kept", "", "kept", "any"))
        assertFalse("a late ask for the older model is not confirmed", askIsThisPhonesPick("newer", "fixture", "older", "fixture"))
        assertFalse("a phone holding only a level does not confirm another phone's model", askIsThisPhonesPick("", "", "guarded", "fixture"))
    }

    @Test fun theSourcesKeepTheRulesTheReviewAskedFor() {
        val vm = source("BeaconViewModel.kt")
        // M1: a pick whose sign-in ended still signs out.
        assertTrue("the pick's catch keeps the sign-out", "if (e is NativeAuthExpiredException) fail(e)" in vm)
        // M3: the pick, its confirm and its read follow the shown chat's own socket, and the socket asks again as the call goes out (R3). The pick and the
        // navigation it outlives are behavioural: NativeApprovalMenuUiTest#queuedModelReachesItsChatAfterNavigation and #aPickWhoseShownChatMovedOnIsNotRebound.
        assertTrue("the alignment picks its socket", "val c = if (active.nativeChatBound(scope.session)) active else active.detached()" in vm)
        assertEquals("the confirm and the level read pick theirs", 2, Regex("val c = active\\.takeIf \\{ it\\.nativeChatBound\\(scope\\.session\\) \\} \\?: active\\.detached\\(\\)").findAll(vm).count())
        assertTrue("the socket asks again as the pick goes out", "val own = native.hasLiveBinding(data.string(\"session_id\"))" in source("data/BeaconClient.kt"))
        // S2: the turn's end reads the level, and a disagreement there waits for Hermes' own next frame instead of saying it did not take.
        assertTrue("the turn's end is where the level is read", "if (event.type == \"done\" && deferredReasoningPicks[scope.key] != null) client?.let { checkKeptReasoning(scope, it) }" in vm)
        assertTrue("a newer tap keeps the slot", "deferredReasoningPicks[scope.key] !== kept" in vm)
        assertTrue("the second read waits for Hermes' own frame", "if (!kept.awaitingHermes) return" in vm)
        assertTrue("Hermes' own frame ends the line it contradicts", "if (notAppliedEnds(level, reasoningPickErrorAbout) && sourceScope == scope) showReasoningPickError(\"\")" in vm)
        // S4: the receipt ends the chain; the capability read follows it, a cached capability may paint the fallback, and only a live answer decides or writes (R1).
        val send = vm.substring(vm.indexOf("private suspend fun sendModelSave("), vm.indexOf("private fun launchReasoningAlignment("))
        assertFalse("the receipt does not wait for the capability read", "alignChatReasoning(" in send)
        assertTrue("the alignment follows the receipt", "launchReasoningAlignment(active, scope" in send)
        assertTrue("the switch still asks Hermes", "val read = try { c.get(path, query) }" in vm)
        assertTrue("a live answer is kept ahead of the cached fallback", "val live = read?.takeIf { it.optBoolean(\"known\") }" in vm)
        assertTrue("only a live answer decides the clamp", "val reported = if (live != null) answer.string(\"value\").ifBlank { displayed } else displayed.ifBlank { answer.string(\"value\") }" in vm)
        // A cached capability never writes: NativeApprovalMenuUiTest#aModelSwitchUsesACachedCapabilityWhenTheReasoningReadFails covers it.
        // S3: every model pick takes the pick path, and the form's own update branch is gone.
        val catalog = source("ui/NativeCatalog.kt")
        assertTrue("a typed model uses the ordinary pick", "tag = \"models-use-typed\", onPick = vm::pickModel" in catalog)
        assertFalse("no form writes a model", "\"/api/session/update\", listOf(Field(\"model\"" in catalog)
        assertFalse("the form's own model branch is gone", "val modelUpdate = form.path ==" in vm)
        val ops = source("data/NativeOperations.kt")
        assertFalse("the command dispatcher no longer writes a level", "if (name in setOf(\"reasoning\", \"fast\"))" in ops)
        assertFalse("the blank confirm pass-through is gone", "\"confirm\" to d.string(\"confirm\")" in ops)
        assertFalse("no untranslated fallback is thrown", "This model needs confirmation." in ops)
        // restoreDraft now also restores the goal chip (chat-feel 444-445); what must stay is row 441's pairing of the whole queue.
        assertTrue("restoreDraft pairs the whole queue", "_chat.update { it.copy(queued = queuePairedOnRender(d.queued, it.raw.rows(\"messages\"))" in vm)
    }

    @Test fun historyIsParsedBeforeTakingTheProjectionWriteLock() {
        val write = source("data/ProjectionDb.kt").substringAfter("suspend fun writeSession(").substringBefore("suspend fun read(")
        val parse = write.indexOf("JSONObject(value)")
        assertTrue(parse >= 0 && parse < write.indexOf("edit {"))
        assertTrue(write.substringAfter("edit {").contains("reconcileWaitingBox(scope, rows)"))
    }

    @Test fun theOutboxChecksAccountOwnershipWhenSelectingTheClient() {
        val job = source("push/OutboxJob.kt")
        val history = job.substringAfter("override suspend fun session(").substringBefore("override suspend fun admission(")
        assertTrue("outboxOwnerSends(owner, client.scope," in job)
        assertTrue("client.get(" in history)
        assertFalse("client.scope ==" in history)
    }

    @Test fun deletedHistoryChecksTheActualQueuedCommandReceiptSize() {
        val check = source("data/DeletedHistory.kt").substringAfter("private fun QueuedMessage.requireDeletedHistoryReceiptFits(")
            .substringBefore("private fun Draft.retainDeletedHistoryRetry(")
        assertTrue("wire = wire" in check && "requireQueueReceiptFits()" in check)
    }
}
