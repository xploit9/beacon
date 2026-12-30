package dev.hermes.android.ui

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import dev.hermes.android.core.json
import dev.hermes.android.data.NativeBoardCard
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.commonmark.node.BulletList
import org.commonmark.node.Paragraph
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * fix-ux (UX-REVIEW-129 and the re-review's NITs). Every case asserts through what `4c14601c` already has, so each one fails on that
 * base and passes with the fix. The view-model NITs are read from the source, as ModelPickResponseSourceTest does: no JVM harness runs it.
 */
class FixUx129Test {
    private val module = requireNotNull(listOf(".", "app", "beacon-android/app").map { File(it) }.firstOrNull { File(it, "src/main/assets/native-skins.json").isFile }) { "Run from the app, the Android project or the repository root." }
    private fun source(path: String) = File(module, path).readText().replace("\r\n", "\n")
    private val palettes = JSONObject(source("src/main/assets/native-skins.json"))
    private fun scheme(skin: String, dark: Boolean): ColorScheme = nativeSkinColorScheme(palettes.getJSONObject(skin).getJSONObject(if (dark) "dark" else "light"), dark)

    // P1-1: the review's own message, sent with "Format your messages" on.
    private val typed = "Plan for Saturday 🌿\nهل نلتقي في المكتبة غدًا؟\nBring the **blue** folder\n- bread\n- milk"

    @Test fun ownTextWithFormattingOnKeepsEveryTypedLine() {
        val document = parseNativeMarkdown(typed)
        val paragraph = document.firstChild as Paragraph
        val shown = inlineAnnotations(paragraph, Color.Black, fileNames = false).text
        assertEquals("each typed line stays its own line", listOf("Plan for Saturday 🌿", "هل نلتقي في المكتبة غدًا؟", "Bring the blue folder"), shown.split('\n'))
        // The list still renders as a list of two items after the paragraph.
        assertEquals(2, (paragraph.next as BulletList).children().count())
    }

    @Test fun aReplyStillJoinsItsSoftLineBreaks() {
        val paragraph = parseNativeMarkdown("one\ntwo").firstChild as Paragraph
        assertEquals("Markdown's own rule holds for Hermes' replies", "one two", inlineAnnotations(paragraph, Color.Black).text)
    }

    // The restored glass uses the original light wash and dark translucency.
    @Test fun glassUsesItsOriginalTranslucentFills() {
        for (skin in NativeSkins.filter { it != "wallpaper" }) for (dark in listOf(false, true)) {
            val s = scheme(skin, dark)
            val expected = if (s.background.luminance() > .5f) .44f else .72f
            assertEquals("$skin dark=$dark", expected, nativeGlassFill(s).alpha, .002f)
        }
    }

    // P1-3: the answered question reads as words, never as JSON.
    private val fruit = "Which fruit do you prefer?"
    private fun responses(vararg rows: JSONObject) = json("responses" to JSONArray(rows.toList()), "outcome" to "submitted").toString()
    private fun answered(question: String, answer: Any?) = json("question" to question, "choices_offered" to JSONArray(listOf("Apple", "Mango")),
        "status" to if (answer == null) "unanswered" else "answered", "user_response" to (answer ?: JSONObject.NULL))

    @Test fun aClarifyCardShowsTheQuestionAndTheAnswerAsRows() {
        val args = json("questions" to JSONArray().put(json("question" to fruit, "choices" to JSONArray(listOf("Apple", "Mango")))))
        val details = toolDetails("clarify", args, responses(answered(fruit, "Mango")))
        assertEquals("no raw question JSON", emptyList<Pair<String, String>>(), details.arguments)
        assertEquals(listOf("Question" to fruit, "Your answer" to "Mango"), details.result)
    }

    @Test fun aClarifyCardReadsTheOlderSingleQuestionArgumentsToo() {
        val args = json("question" to fruit, "choices" to JSONArray(listOf("Apple", "Mango")))
        assertEquals(listOf("Question" to fruit), toolDetails("clarify", args, null).arguments)
        assertEquals(listOf("Question" to fruit, "Your answer" to "Mango"), toolDetails("clarify", args, responses(answered(fruit, "Mango"))).result)
    }

    @Test fun severalQuestionsListEachAnswerAndAQuestionLeftOpenSaysSo() {
        val args = json("questions" to JSONArray().put(json("question" to fruit)).put(json("question" to "Which days?", "multi_select" to true)).put(json("question" to "Anything else?")))
        val details = toolDetails("clarify", args, responses(answered(fruit, "Mango"), answered("Which days?", JSONArray(listOf("Monday", "Friday"))), answered("Anything else?", null)))
        assertEquals(listOf("Question" to fruit, "Your answer" to "Mango", "Question" to "Which days?", "Your answer" to "Monday, Friday", "Question" to "Anything else?", "Not answered" to ""), details.result)
        assertEquals("at the question it is about", listOf("Question" to "Anything else?", "Not answered" to "", "Question" to fruit, "Your answer" to "Mango"),
            toolDetails("clarify", args, responses(answered("Anything else?", null), answered(fruit, "Mango"))).result)
    }

    @Test fun aClarifyRecordOfAnotherShapeKeepsTheGenericRows() {
        val details = toolDetails("clarify", json("topic" to "fruit"), json("note" to "later").toString())
        assertEquals(listOf("Topic" to "fruit"), details.arguments)
        assertEquals(listOf("Note" to "later"), details.result)
    }

    @Test fun hermesEmptyReplyPlaceholderShowsNoBubble() {
        assertEquals("", safeHistoryMessagePresentation("assistant", "(empty)").text)
        assertEquals("", safeHistoryMessagePresentation("assistant", " (empty)\n").text)
        assertEquals("the owner's own words stay", "(empty)", safeHistoryMessagePresentation("user", "(empty)").text)
        assertEquals("a reply that only mentions it stays", "It was (empty) before.", safeHistoryMessagePresentation("assistant", "It was (empty) before.").text)
    }

    // P1-4: a resumed runtime's zero before its first turn is no reading.
    @Test fun aZeroContextWithoutAWindowIsNotShown() {
        val restarted = sessionUsageFigures(json("input_tokens" to 12_000, "output_tokens" to 63, "context_used" to 0))
        assertNull("no 0 Context used", restarted.used)
        assertEquals(12_000L, restarted.input)
        assertEquals("a real zero inside a window still reads 0%", 0L, sessionUsageFigures(json("context_length" to 100, "context_used" to 0)).used)
        assertEquals("a count without a window still shows", 8_000L, sessionUsageFigures(json("context_used" to 8_000)).used)
    }

    // P2-10: every chat-menu row has its own icon, not the overflow glyph.
    @Test fun everyChatMenuRowHasItsOwnIcon() {
        val actions = listOf("New conversation", "Rename", "Pin", "Archive", "Branch", "Model & provider", "Reasoning", "Toolsets", "Compress context", "Undo last turn", "Usage", "Delete conversation")
        for (pinned in listOf(false, true)) for (archived in listOf(false, true)) for (action in actions) {
            val label = conversationActionLabel(action, pinned, archived).replaceFirstChar { it.uppercase() }
            assertNotEquals("'$label' shows the overflow glyph", Icons.Rounded.MoreHoriz, chatActionIcon(label))
        }
    }

    // Re-review NIT 1: a hand-off with no connection at the send says why instead of vanishing.
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aHandOffThatCouldNotBeSentSaysSoAndPutsTheCardBack() = runTest {
        val handOff = KanbanHandOff()
        val card = NativeBoardCard("t_a", "Water the plants", "", "todo", "", 0)
        assertTrue(handOff.give(this, card, "default") { null })
        assertEquals(card.id, handOff.pending?.card?.id)
        advanceUntilIdle()
        assertNull("the card is back to unassigned", handOff.pending)
        assertTrue("no receipt for a send that never left", handOff.receipts.isEmpty())
        // S4: what Retry needs, the same card and assignee, is kept while another task is given, until this one is given again.
        val other = card.copy(id = "t_b")
        assertTrue(handOff.give(this, other, "default") { other.copy(assignee = "default") })
        advanceUntilIdle()
        val lost = handOff.lost.values.single()
        assertEquals(card to "default", lost.card to lost.assignee)
        assertTrue(handOff.give(this, lost.card, lost.assignee) { card.copy(assignee = "default") })
        advanceUntilIdle()
        assertTrue(handOff.lost.isEmpty())
        assertEquals(setOf("t_a", "t_b"), handOff.receipts.keys)
    }

    private fun vm() = source("src/main/java/dev/hermes/android/BeaconViewModel.kt")

    // Re-review NIT 2: the model chain has the same renewed-credential admission as reasoning.
    @Test fun aModelSaveKeepsItsReceiptAcrossARenewedSignIn() {
        val text = vm()
        val at = text.indexOf("val retainReceipt = reasoning || pickerScope != null")
        val admission = text.lastIndexOf("val admission = if (", at)
        assertTrue("action() reads the admission before its receipt gate", at > 0 && admission in (at - 1500) until at)
        val condition = text.substring(admission, text.indexOf(")", admission + "val admission = if (".length) + 1)
        assertTrue("admission is read for every picker save, not only reasoning: $condition", condition.contains("pickerScope != null"))
    }

    // Re-review NIT 3: the outbox's observed send times are ordinary rows committed with the settlement.
    @Test fun theOutboxSendTimesAreOrdinaryRowsInTheSettlementTransaction() {
        val settlement = vm().substringAfter("private suspend fun settleOutboxAnswer(", "")
            .substringBefore("private suspend fun askAgainSaved(")
        assertTrue("settlement adds the send time to its evidence", settlement.contains("putOutboxSendTime(send, row)"))
        assertTrue("settlement passes the evidence to the store", settlement.contains("app.cache.finishQueued(send, raw, evidence,"))

        val finish = source("src/main/java/dev/hermes/android/data/OutboxStore.kt")
            .substringAfter("internal suspend fun ProjectionCache.finishQueued(", "").substringBefore("\n}\n")
        val evidenceWrite = finish.indexOf("evidence.forEach { (kind, value) -> write(scope, kind, value) }")
        assertTrue("the transaction writes evidence before removing the receipt",
            finish.indexOf("= edit {") in 0 until evidenceWrite &&
                evidenceWrite in 0 until finish.indexOf("delete(scope, \"pending\")"))

        val edit = source("src/main/java/dev/hermes/android/data/ProjectionDb.kt")
            .substringAfter("internal inner class Edit(", "").substringBefore("\n    }\n")
        assertTrue("the transaction's ordinary writes default to unprotected",
            edit.contains("suspend fun write(scope: Scope, kind: String, value: String, protected: Boolean = false, updated: Long = 0L)"))
    }
}
