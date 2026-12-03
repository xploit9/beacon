package dev.hermes.android

import dev.hermes.android.core.json
import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.conversationActionFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Controls-129: the model and reasoning pickers settle at the tap, and a refusal is what rolls them back. The view model's run is proven on the
 * device (NativeApprovalMenuUiTest); these pin the order and the failure contract that the old completion-cause rollback never reached.
 */
class ModelPickResponseSourceTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private fun source(path: String) = File(module, path).readText().replace("\r\n", "\n")
    private fun vm() = source("src/main/java/dev/hermes/android/BeaconViewModel.kt")
    private fun catalog() = source("src/main/java/dev/hermes/android/ui/NativeCatalog.kt")
    private fun body(text: String, signature: String): String {
        val start = text.indexOf(signature)
        require(start >= 0) { "missing $signature" }
        return text.substring(start, text.indexOf("\n    }", start))
    }
    /** An expression-bodied helper ends at its blank line, not at the next function's brace. */
    private fun lineBlock(text: String, signature: String): String {
        val start = text.indexOf(signature)
        require(start >= 0) { "missing $signature" }
        val end = text.indexOf("\n\n", start).takeIf { it >= 0 } ?: text.length
        return text.substring(start, end)
    }

    @Test fun aModelPickClosesTheSheetAndShowsTheModelBeforeHermesAnswers() {
        val pick = body(vm(), "fun pickModel(model: String, provider: String)")
        val close = pick.indexOf("closeCatalog()")
        val send = pick.indexOf("queuePick(modelSaves")
        assertTrue("the sheet closes at the tap, not in the answer", close >= 0 && send > close)
        assertTrue("the composer gets the tapped pair at once", pick.contains("chatWithModelSelection"))
    }

    @Test fun aRefusalReachesThePickerThroughAFailureCallbackNotACompletionCause() {
        val text = vm()
        val send = body(text, "private suspend fun sendModelSave(")
        assertTrue("the save tells the picker when Hermes refused it", send.contains("onFailure = { accepted = false }"))
        assertTrue("the settled chain is told what Hermes accepted", send.contains("accepted = true"))
        assertTrue("a refusal restores the last accepted pair", send.contains("restoreModelSelection(it, model, provider, chain.rollback)"))
        assertFalse("action() never completes its job with the refusal, so a completion cause cannot decide this",
            text.contains("if (cause != null && sourceScope == scope && _chat.value.sessionId == scope.session)"))
        assertTrue("action() reports its own refusal to the caller that asked", body(text, "fun action(").contains("onFailure?.invoke("))
    }

    @Test fun aSecondModelPickWaitsForTheFirstAndIsSentNext() {
        val pick = body(vm(), "fun pickModel(model: String, provider: String)")
        assertFalse("a tap while Hermes answers is never silently dropped", pick.contains("_modelSaving.value.isNotBlank()) return"))
        val queue = body(vm(), "private fun <T : Any, R> queuePick(")
        assertTrue("the model picker uses the per-chat queue", pick.contains("queuePick(modelSaves") && pick.contains("send = ::sendModelSave"))
        assertTrue("the newest tap waits for the running save", queue.contains("running.taps.tap(pick)"))
        assertTrue("each answer advances the queue", queue.indexOf("send(chain, next)") in 0 until queue.lastIndexOf("chain.taps.settle()"))
        assertFalse("a queued send leaves the reopened sheet alone", queue.contains("closeCatalog()"))
    }

    @Test fun theReasoningPickerAcceptsASecondTapAndRollsBackThroughItsFailure() {
        val text = vm()
        val pick = body(text, "fun setReasoning(effort: String)")
        assertFalse("a tap while Hermes answers is never silently dropped", pick.contains("_reasoningSaving.value) return"))
        assertFalse("the old pending-action gate is gone too", pick.contains("|/api/reasoning\"]?.isCompleted == false) return"))
        assertTrue("the newest effort uses the same queue", pick.contains("queuePick(reasoningSaves") && pick.contains("send = ::sendReasoningSave"))
        assertTrue("the sheet leaves at the tap", pick.indexOf("closeCatalog()") in 0 until pick.indexOf("queuePick("))
        val send = body(text, "private suspend fun sendReasoningSave(")
        assertTrue("the reasoning save reports its refusal to the picker", send.contains("onFailure = { accepted = false }"))
        assertTrue("and restores the level the chat had", send.contains("restoreReasoningSelection(state, effort, previous)"))
    }

    @Test fun theComposerShowsTheTappedReasoningLevelAtOnce() {
        val helper = lineBlock(vm(), "internal fun chatWithReasoningSelection(")
        assertTrue("the composer reads sessionReasoningEffort first", helper.contains("sessionReasoningEffort = effort"))
    }

    @Test fun bothPickersStayUsableWhileHermesAnswers() {
        val ui = catalog()
        assertFalse("the model rows are not disabled by the save", ui.contains("enabled = !loading && !modelPending, tag ="))
        assertFalse("a reasoning level can be picked while an earlier one is applying", ui.contains("enabled = !reasoningPending"))
    }

    @Test fun aRefusedModelUpdateRollsBackToTheLastAcceptedPairAndKeepsItsMessage() {
        val old = ChatState(sessionId = "chat", raw = json("model" to "old", "model_provider" to "p"))
        val optimistic = chatWithModelSelection(old, "new", "q")
        val restored = restoreModelSelection(optimistic, "new", "q", old.raw)
        assertEquals("old", restored.raw.getString("model"))
        assertEquals("p", restored.raw.getString("model_provider"))
        val message = conversationActionFailure("/api/session/update", ApiFailure(409, "refused")).message.orEmpty()
        assertTrue("the closed sheet leaves a line that says the model did not change: $message", message.contains("model", true))
    }

    @Test fun aRefusedReasoningUpdateRollsBackTheShownLevelAndKeepsItsMessage() {
        val old = ChatState(sessionId = "chat", raw = json("reasoning_effort" to "low"), sessionReasoningEffort = "low")
        val optimistic = chatWithReasoningSelection(old, "high")
        val restored = restoreReasoningSelection(optimistic, "high", old.raw.opt("reasoning_effort"))
        assertEquals("low", restored.raw.getString("reasoning_effort"))
        val message = conversationActionFailure("/api/reasoning", ApiFailure(409, "refused")).message.orEmpty()
        assertTrue("the closed sheet leaves a line that says reasoning did not change: $message", message.contains("reasoning", true))
    }
}
