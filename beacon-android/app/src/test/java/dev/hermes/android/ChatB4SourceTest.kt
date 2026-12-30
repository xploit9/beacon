package dev.hermes.android

import dev.hermes.android.ui.completedReplyIdAfter
import dev.hermes.android.ui.ownMessageIndices
import dev.hermes.android.ui.ownMessageTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Source contracts whose runnable request order and semantics are proven by the focused device tests. */
class ChatB4SourceTest {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-locales.json").isFile })
    private fun source(path: String) = File(module, path).readText().replace("\r\n", "\n")
    private fun vm() = source("src/main/java/dev/hermes/android/BeaconViewModel.kt")
    private fun chat() = source("src/main/java/dev/hermes/android/ui/ChatScreen.kt")
    private fun body(text: String, signature: String): String {
        val start = text.indexOf(signature)
        require(start >= 0) { "missing $signature" }
        val end = text.indexOf("\n    }", start).takeIf { it >= 0 }
            ?: text.indexOf("\n}", start).takeIf { it >= 0 } ?: text.length
        return text.substring(start, end)
    }

    @Test fun anotherModelIsAcceptedBeforeTheFailedTurnIsRewoundAndResent() {
        val text = vm()
        val pick = body(text, "fun pickModel(model: String, provider: String)")
        assertTrue("the retry target is captured before the sheet closes", pick.contains("modelRetryTarget") &&
            pick.indexOf("modelRetryTarget") < pick.indexOf("closeCatalogKeepingModelRetry()"))
        assertTrue("the accepted model save carries the preserved replacement", pick.contains("afterAccepted") && pick.contains("replaceSavedTurn"))
        val send = body(text, "private suspend fun sendModelSave(")
        val accepted = send.indexOf("accepted = true")
        val deferred = send.indexOf("if (deferred) { modelRetryTarget = null; return }")
        val retry = send.indexOf("chain.afterAccepted?.invoke()")
        assertTrue("the callback is after Hermes accepted the model", accepted >= 0 && retry > accepted)
        assertTrue("a deferred model never resends", deferred in 0 until retry)
        assertTrue("the model answer is joined before the replacement starts", send.indexOf("}.join()") in 0 until retry)
        val visibility = body(chat(), "val modelRetry =")
        assertTrue("a non-retryable Hermes failure gets no model resend", visibility.contains("fix == dev.hermes.android.data.TurnFix.TryAgain") &&
            visibility.contains("fix == dev.hermes.android.data.TurnFix.ChangeModel"))
    }

    @Test fun anotherModelRetrySurvivesPickerRefreshReconnectAndCustomModelHandoff() {
        assertTrue(modelRetrySurvivesPickerOpen("Model & provider", "Model & provider", preserve = false))
        assertTrue(modelRetrySurvivesPickerOpen("", "Model & provider", preserve = true))
        assertFalse(modelRetrySurvivesPickerOpen("", "Model & provider", preserve = false))
        assertFalse(modelRetrySurvivesPickerOpen("Reasoning", "Model & provider", preserve = false))

        val text = vm()
        val open = body(text, "fun openCatalog(kind: String, preserveModelRetry: Boolean = false)")
        assertTrue("a refresh or reconnect reopens the same sheet without dropping the target",
            open.contains("modelRetrySurvivesPickerOpen(_catalog.value, kind, preserveModelRetry)"))
        assertTrue("explicit dismissal clears both the picker and its retry target",
            text.contains("fun closeCatalog() { modelRetryTarget = null; _catalog.value = \"\" }"))
        assertTrue("a form or pick handoff hides the picker while the pick settles",
            text.contains("internal fun closeCatalogKeepingModelRetry() { _catalog.value = \"\" }"))
        val pick = body(text, "fun pickModel(model: String, provider: String)")
        assertTrue("the accepted pick still owns the captured retry", pick.contains("modelRetryTarget") &&
            pick.contains("closeCatalogKeepingModelRetry()") && pick.contains("afterAccepted"))
        val send = body(text, "private suspend fun sendModelSave(")
        assertTrue("a refused pick retires the retry target", send.contains("if (!accepted) {\n            modelRetryTarget = null"))
        assertTrue("a deferred pick retires the retry target", send.contains("if (deferred) { modelRetryTarget = null; return }"))
        assertTrue("an accepted pick retires the retry target after updating the chat",
            send.contains("modelRetryTarget = null\n        if (chain.taps.waiting == null)"))
        assertTrue("typing a model uses the same pick that owns the retry target",
            source("src/main/java/dev/hermes/android/ui/NativeCatalog.kt").contains("tag = \"models-use-typed\", onPick = vm::pickModel"))
        assertTrue("switching chats clears the target with the picker",
            body(text, "private fun clearScreenDetails(").contains("if (!keepPicker) { _catalog.value = \"\"; modelRetryTarget = null;"))
    }

    @Test fun completedRepliesUseALiveRegionAndNoDirectAnnouncementRemains() {
        val direct = File(module, "src/main").walkTopDown().filter { it.extension == "kt" }.flatMap { file ->
            Regex("""\w*\.announceForAccessibility\([^)]*\)""").findAll(file.readText()).map { "${file.name}: ${it.value}" }
        }.toList()
        // The one allowed: a tap that needs the sign-in changes no word of the bar, so a live region would stay silent.
        assertEquals("direct announcements", listOf("DeliveryBanner.kt: view.announceForAccessibility(words)"), direct)
        val text = chat()
        assertTrue("the completed reply id is recorded", text.contains("completedReplyId"))
        assertTrue("the newest completed reply is polite", text.contains("LiveRegionMode.Polite"))
    }

    @Test fun eventCardFaceAndDescriptionKeepEveryLine() {
        val text = source("src/main/java/dev/hermes/android/ui/BeaconEventCard.kt")
        val card = body(text, "internal fun BeaconEventCard(")
        assertTrue("the face has its own translated title and name", card.contains("event-face:") && card.contains("val face"))
        assertTrue("the card exposes a description", card.contains("contentDescription = description"))
        assertTrue("Hermes' sentence is composed before the preview", card.indexOf("event.spoken") >= 0 &&
            card.indexOf("event.spoken") < card.lastIndexOf("event.preview"))
        assertFalse("the old separate face detail is gone", card.contains("if (event.detail.isNotBlank()) Text("))
    }

    @Test fun ownMessageRailUsesVisiblePositionsAfterSourceRowsFold() {
        val rows = listOf(
            IndexedValue(2, Message("answer-1", "assistant", "Answer")),
            IndexedValue(5, Message("own-1", "user", "First")),
            IndexedValue(9, Message("answer-2", "assistant", "Answer")),
            IndexedValue(12, Message("own-2", "user", "Second")),
        )
        val targets = ownMessageIndices(rows, prefix = 1)
        assertEquals(listOf(2, 4), targets)
        assertEquals(2, ownMessageTarget(targets, current = 3, older = true))
        assertEquals(4, ownMessageTarget(targets, current = 3, older = false))
    }

    @Test fun newestModelTapOwnsTheRetryCallback() {
        val queue = body(vm(), "private fun <T : Any, R> queuePick(")
        assertTrue(queue.contains("running.afterAccepted = afterAccepted"))
        assertFalse(queue.contains("if (afterAccepted != null) running.afterAccepted"))
    }

    @Test fun explicitResendClearsTheTapGuardAndKeepsTheOriginalIdentity() {
        val text = vm()
        val resend = body(text, "fun resendPendingSend(id: String)")
        val tap = body(text, "private fun askAgainAfterTap(id: String)")
        assertTrue(resend.contains("canResendPendingSend(id)"))
        assertTrue(resend.contains("askAgainAfterTap(id)"))
        assertTrue(tap.contains("pending[scope.key]?.takeIf { it.id == id }"))
        assertTrue(tap.contains("askedAgain.remove(send.id)"))
        assertTrue(tap.contains("askAgainUnconfirmed(explicit = true)"))
        assertTrue(tap.contains("if (job == null && previous != null) askedAgain[send.id] = previous"))
    }

    @Test fun liveRegionSkipsFailedAndLearningRows() {
        val old = Message("old", "assistant", "Old answer")
        val prompt = Message("prompt", "user", "Prompt")
        val fresh = Message("fresh", "assistant", "Fresh answer")
        val failed = Message("failed", "assistant", "Failed", displayKind = "failed_turn")
        val learning = Message("learning", "assistant", "Learned", displayKind = "learning")
        assertEquals("fresh", completedReplyIdAfter(listOf(old, prompt, fresh), previousAssistantIds = setOf("old")))
        assertEquals(null, completedReplyIdAfter(listOf(old, prompt, failed), previousAssistantIds = setOf("old")))
        assertEquals("fresh", completedReplyIdAfter(listOf(old, prompt, fresh, learning), previousAssistantIds = setOf("old")))
        assertEquals(null, completedReplyIdAfter(listOf(old, prompt, learning), previousAssistantIds = setOf("old")))
        assertEquals("fresh", completedReplyIdAfter(listOf(learning, old, prompt, fresh), previousAssistantIds = setOf("old", "learning")))
        assertEquals("fresh", completedReplyIdAfter(listOf(prompt, fresh), previousAssistantIds = setOf("old")))
        assertEquals("fresh", completedReplyIdAfter(listOf(old, failed, prompt, fresh), previousAssistantIds = setOf("old", "failed")))
    }
}
