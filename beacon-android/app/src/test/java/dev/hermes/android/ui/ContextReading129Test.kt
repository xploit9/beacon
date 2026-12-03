package dev.hermes.android.ui

import dev.hermes.android.core.json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** context-129: what a usage answer with no reading (Hermes holds no agent for the chat) keeps of the chat's saved reading. */
class ContextReading129Test {
    private val model = "synthetic-model"
    /** The app's record after a read with the chat's agent loaded: session.stats plus its context_breakdown (NativeOperations). */
    private fun saved(compressions: Int = 0, savedModel: String = model) = json("input_tokens" to 24_000, "output_tokens" to 3_000, "prompt_tokens" to 24_000,
        "context_tokens" to 384_000, "context_length" to 1_000_000, "context_used" to 384_000, "context_max" to 1_000_000, "context_percent" to 38,
        "context_source" to "provider_usage", "context_estimated" to false, "compression_count" to compressions, "model" to savedModel)
    /** Hermes with no agent loaded (gateway/session_usage.py `_context(None, None)`, `_stored_breakdown`'s 0/0/0), with the stored row's totals filled in. */
    private fun agentless(compressions: Int = 0, input: Int = 26_000, output: Int = 3_400) = json("input_tokens" to input, "output_tokens" to output,
        "prompt_tokens" to input, "completion_tokens" to output, "last_prompt_tokens" to 0, "context_tokens" to 0, "context_length" to JSONObject.NULL,
        "context_percent" to 0, "context_source" to "provider_usage", "context_estimated" to false, "compression_count" to compressions, "model" to "")
    private fun ring(usage: JSONObject, replies: Boolean = true) = composerContextUsage(sessionUsageFigures(usage), replies)

    @Test fun anAnswerWithNoReadingKeepsTheSavedOccupancyAndItsOwnFreshTotals() {
        val fresh = agentless()
        assertNull("Hermes' own answer has no ring", ring(fresh))
        val kept = usageKeepingReading(saved(), fresh, model)
        assertEquals(ComposerContextUsage(38, 384_000, 1_000_000), ring(kept))
        assertEquals("the stored row's totals are the fresh ones", 26_000, kept.getInt("input_tokens"))
        assertFalse("no fresh zero is left beside the saved figures", kept.has("last_prompt_tokens"))
        assertEquals(1_000_000, kept.getInt("context_length"))
        assertEquals("the kept reading keeps the model it was measured under", model, kept.getString("model"))
        // Kept again on the next answer with no agent, a reading of another model is still refused.
        assertNull(ring(usageKeepingReading(kept, agentless(), "other-model")))
    }

    @Test fun withNoCountersEitherTheSavedTotalsKeepTheRingFromReadingAsUncounted() {
        val fresh = agentless(input = 0, output = 0)
        assertNull("the uncounted-chat rule hides it", ring(usageKeepingReading(null, fresh, model)))
        val kept = usageKeepingReading(saved(), fresh, model)
        assertEquals(38, ring(kept)?.percent)
        assertEquals(24_000, kept.getInt("input_tokens"))
    }

    /** Hermes' agent rebuilt with no model call yet: a window and 0 used, which Hermes itself shows as no reading (agent/context_breakdown.py context_usage_fields). */
    @Test fun aRebuiltAgentsZeroIsNoReadingSoTheSavedOneStays() {
        val fresh = json("input_tokens" to 26_000, "output_tokens" to 3_400, "last_prompt_tokens" to 0, "context_tokens" to 0, "context_length" to 1_000_000,
            "compression_count" to 0, "model" to model)
        assertEquals("on its own it reads 0 %, as the Usage page keeps it", 0, ring(fresh)?.percent)
        assertEquals(38, ring(usageKeepingReading(saved(), fresh, model))?.percent)
    }

    @Test fun aRealReadingAlwaysWins() {
        val fresh = json("input_tokens" to 30_000, "output_tokens" to 4_000, "context_used" to 450_000, "context_max" to 1_000_000, "context_percent" to 45,
            "compression_count" to 0, "model" to model)
        assertSame(fresh, usageKeepingReading(saved(), fresh, model))
        assertEquals(45, ring(fresh)?.percent)
    }

    @Test fun aCompressionSinceTheReadingDropsIt() {
        assertNull(ring(usageKeepingReading(saved(compressions = 0), agentless(compressions = 1), model)))
        assertNotNull("the same count keeps it", ring(usageKeepingReading(saved(compressions = 1), agentless(compressions = 1), model)))
    }

    @Test fun aReadingOfAnotherModelIsNotThisModelsShare() {
        assertNull(ring(usageKeepingReading(saved(savedModel = "other-model"), agentless(), model)))
        assertNotNull("an unknown model on either side keeps it", ring(usageKeepingReading(saved(savedModel = ""), agentless(), model)))
        assertNotNull(ring(usageKeepingReading(saved(), agentless(), "")))
    }

    @Test fun aFreshAnswerNamingAnotherModelDropsTheSavedReadingThoughThisPhoneStillShowsTheOld() {
        // A second client moved the chat to B: the saved reading and this phone's chat still name A, Hermes' fresh answer names B with nothing measured yet.
        val merged = usageKeepingReading(saved(savedModel = "model-a"), agentless().put("model", "model-b"), "model-a")
        assertNull("A's 38% is not B's share", ring(merged))
        assertEquals("model-b", merged.getString("model"))
        assertNotNull("the same model named everywhere keeps it", ring(usageKeepingReading(saved(), agentless().put("model", model), model)))
    }

    @Test fun nothingSavedOrNoSavedReadingKeepsHermesAnswer() {
        val fresh = agentless()
        assertSame(fresh, usageKeepingReading(null, fresh, model))
        val noReading = json("input_tokens" to 1, "output_tokens" to 1, "context_length" to 1_000_000)
        assertSame(fresh, usageKeepingReading(noReading, fresh, model))
    }

    /** Part 2: Hermes' session.usage frame (gateway/session_usage.py usage_frame = session.stats' dict + its `usage` view) and message.complete's `usage`. */
    private fun frame(used: Int) = json("input_tokens" to 25_000, "output_tokens" to 3_100, "last_prompt_tokens" to used - 400, "context_tokens" to used,
        "context_length" to 1_000_000, "context_source" to "provider_usage", "compression_count" to 0, "model" to model,
        "usage" to json("model" to model, "input" to 25_000, "output" to 3_100, "context_used" to used - 400, "context_max" to 1_000_000,
            "context_percent" to Math.round((used - 400) / 10_000.0).toInt(), "context_source" to "provider_usage", "context_estimated" to false))

    @Test fun aUsageFrameMovesTheReadingInPlaceAndKeepsTheSavedTotals() {
        val moved = usageFromStream(saved(), frame(450_000))
        assertEquals("the frame's own session.stats figure, as the read's", ComposerContextUsage(45, 450_000, 1_000_000), ring(moved!!))
        assertFalse("the earlier breakdown figures do not shadow it", moved.has("context_used") || moved.has("context_percent"))
        assertEquals("the saved totals stay", 24_000, moved.getInt("input_tokens"))
    }

    @Test fun aFirstFrameWithNothingSavedBringsTheRingAndItsTotals() {
        val first = usageFromStream(null, frame(220_000))
        assertEquals(22, ring(first!!)?.percent)
        assertEquals(25_000, first.getInt("input_tokens"))
    }

    @Test fun messageCompleteCarriesOnlyTheViewAndItFillsOnlyAChatWithNoReading() {
        val view = json("session_id" to "chat-a", "status" to "completed", "usage" to frame(300_000).getJSONObject("usage"))
        assertEquals(ComposerContextUsage(30, 299_600, 1_000_000), ring(usageFromStream(null, view)!!))
        // The view leaves out the last reply's own tokens: after the turn's closing frame it would step the ring back.
        val closed = usageFromStream(saved(), frame(300_000))!!
        assertNull(usageFromStream(closed, view))
    }

    /** qafix-a row 5 (Root, 1 Dec): only a chat this phone created that has had no turn skips the stored-totals read; every other chat still reads them (ff1d3ed3). */
    @Test fun onlyANewChatWithNoTurnSkipsTheStoredTotalsRead() {
        val turn = listOf(dev.hermes.android.Message("1", "user", "Synthetic question"), dev.hermes.android.Message("2", "assistant", "Synthetic answer"))
        assertFalse("a chat created here with no turn holds zero totals", contextRingReadsStoredTotals(createdHere = true, messages = emptyList()))
        assertTrue("a chat this phone did not create reads them", contextRingReadsStoredTotals(createdHere = false, messages = emptyList()))
        assertTrue("a chat this phone did not create, with turns, reads them", contextRingReadsStoredTotals(createdHere = false, messages = turn))
        assertTrue("a chat created here that has had a turn reads them", contextRingReadsStoredTotals(createdHere = true, messages = turn))
    }

    @Test fun aFrameWithNoReadingChangesNothing() {
        assertNull(usageFromStream(saved(), json("input_tokens" to 0, "output_tokens" to 0, "context_tokens" to 0, "context_length" to JSONObject.NULL)))
        assertNull(usageFromStream(saved(), json("status" to "completed")))
    }
}
