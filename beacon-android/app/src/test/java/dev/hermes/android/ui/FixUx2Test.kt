package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** fix-ux2 (REVIEW-FIXUX-129 #2). Each case reads through what `51731552` already has, so it fails there and passes with the fix. */
class FixUx2Test {
    private val fruit = "Which fruit do you prefer?"
    private val args = json("questions" to JSONArray().put(json("question" to fruit)))
    private val notice = "No reply came in time."

    private fun result(outcome: String?, notice: String? = null, answer: String? = null) = json(
        "responses" to JSONArray().put(json("question" to fruit, "choices_offered" to JSONArray(listOf("Apple", "Mango")),
            "status" to if (answer == null) "unanswered" else "answered", "user_response" to (answer ?: JSONObject.NULL))),
    ).apply { outcome?.let { put("outcome", it) }; notice?.let { put("notice", it) } }.toString()

    @Test fun aClarifyThatTimedOutSaysOnlyThatItWasNotAnswered() {
        val rows = toolDetails("clarify", args, result("timed_out", notice)).result
        assertEquals(listOf("Question" to fruit, "Not answered" to ""), rows)
    }

    @Test fun aClarifyNoticeDoesNotLeakThroughGenericResultRows() {
        val raw = json("note" to "later", "notice" to notice).toString()
        assertEquals(listOf("Note" to "later"), toolDetails("clarify", null, raw).result)
    }

    @Test fun aClarifyThatWasCancelledSaysItWasNotAnsweredWithoutANotice() {
        val rows = toolDetails("clarify", args, result("cancelled")).result
        assertEquals(listOf("Question" to fruit, "Not answered" to ""), rows)
    }

    @Test fun aSubmittedClarifyNeedsAnAnswerButAnOlderResultWithoutAnOutcomeClaimsNothing() {
        assertEquals(listOf("Question" to fruit, "Your answer" to "Mango"), toolDetails("clarify", args, result("submitted", answer = "Mango")).result)
        assertEquals("a submit whose answer was left blank", listOf("Question" to fruit, "Not answered" to ""), toolDetails("clarify", args, result("submitted")).result)
        assertEquals("no outcome recorded: nothing to claim", listOf("Question" to fruit), toolDetails("clarify", args, result(null)).result)
    }

    @Test fun bothHermesVersionsKeepPartialAnswersAndDistinguishSkippedFromAnswered() {
        for (pin in listOf("hermes-2e0157dd", "hermes-upstream")) {
            val replies = JSONObject(requireNotNull(javaClass.getResource("/repairs-168-$pin.json")).readText()).getJSONObject("clarifications")
            val skipped = toolDetails("clarify", args, replies.getJSONObject("submitted").toString()).result
            assertEquals(listOf("Question" to fruit, "Question" to "How many?", "Not answered" to ""), skipped)
            val partial = toolDetails("clarify", args, replies.getJSONObject("timed_out").toString()).result
            assertEquals(listOf("Question" to fruit, "Your answer" to "Mango", "Question" to "How many?", "Not answered" to ""), partial)
        }
    }
}
