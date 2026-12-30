package dev.hermes.android

import dev.hermes.android.core.LiveAssistantBoundary
import dev.hermes.android.core.json
import dev.hermes.android.data.localizedTurnLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HermesWaitLineTest {
    private val now = 1_000_000L

    /** What the owner reads [elapsedMs] after the frame arrived, in a language that brackets every sentence. */
    private fun read(line: String, elapsedMs: Long = 0L): String =
        localizedTurnLine(phoneWaitLine(line, now), translate = { "[$it]" }, clock = { "" }, english = false, nowMs = now + elapsedMs)

    @Test fun waitingOnModelBecomesTheLocalizedPhoneStateWithoutEscMechanics() {
        val phone = phoneWaitLine("⏳ waiting on m … press Esc to stop")

        assertEquals("Waiting for the model", phone)
        assertFalse(phone.contains("Esc"))
        val localized = localizedTurnLine(phone,
            translate = { key -> if (key == "Waiting for the model") "Wartet auf das Modell" else key },
            clock = { "" }, english = false)
        assertEquals("Wartet auf das Modell", localized)
    }

    @Test fun aSilentModelIsAWaitWhoseClockRunsOn() {
        val line = "⏳ waiting on synthetic-model — 45s waiting for the first provider event (auto-reconnect: TTFB watchdog in 15s)"
        assertEquals("[Waiting for the model · 0:45]", read(line))
        assertEquals("[Waiting for the model · 1:05]", read(line, 20_000))
        assertEquals("[Waiting for the model · 0:30]", read("⏳ still waiting on synthetic-model — 30s waiting for the first provider event after reconnect"))
        assertEquals("[Waiting for the model · 0:30]", read("⏳ waiting on synthetic-model — provider stream open; 30s without substantive model progress"))
        assertEquals("[Waiting for the model · 2:00]", read("⏳ waiting on synthetic-model — stream open; 120s without stream output"))
    }

    @Test fun aLocalModelLoadsWithItsPercent() {
        assertEquals("[Loading the model · 42%]", read("⏳ loading synthetic-9b into memory — 42% (responses start once the model is loaded)"))
        assertEquals("[Reading the chat · 31%]", read("⚙ processing prompt — 31%"))
        assertEquals("[Reading the chat]", read("⚙ processing prompt"))
    }

    @Test fun aRetryCountsDownToZeroInEveryShapeHermesSendsIt() {
        val busy = "⏳ Provider temporarily unavailable — retrying automatically in 30s (cycle 2/5); send /stop to cancel"
        assertEquals("[Model busy · trying again in 0:30]", read(busy))
        assertEquals("[Model busy · trying again in 0:02]", read(busy, 28_000))
        // From zero on there is no clock: Hermes' next word can be long in coming.
        assertEquals("[Waiting for the model]", read(busy, 30_000))
        assertEquals("[Waiting for the model]", read(busy, 90_000))
        assertTrue(waitTicks(phoneWaitLine(busy, now), now + 28_000))
        assertFalse(waitTicks(phoneWaitLine(busy, now), now + 30_000))
        assertEquals("[Trying again in 0:15]", read("⏳ waiting on provider — retrying in 15s (attempt 2/5)"))
        assertEquals("[Trying again in 0:08]", read("⏳ Retrying in 8.0s (attempt 1/3)..."))
        assertEquals("[Model busy · trying again in 0:15]", read("⏳ the free model is busy — retrying in 15s (attempt 2/5)"))
        assertEquals("[Limit reached · trying again in 2:00]", read("⏱️ Rate limited. Waiting 120.0s (attempt 2/3)..."))
        assertEquals("[Limit resets in ~[5 min] · trying again in 5:00]", read("⏳ rate limited — resets in ~5m, retrying in 300s (attempt 1/3)"))
        assertEquals("[Limit resets in ~[2 h] [10 min] · trying again in 10:00]", read("⏱️ Rate limited. Resets in ~2h 10m. Waiting 600.0s (attempt 2/3)..."))
        assertEquals("[Trying again in 0:05]", read("⚠️ Empty response from model — retrying (1/3) in 5s"))
    }

    @Test fun theHeaderSaysTheReasonOfACountedWaitAndNoClock() {
        fun header(raw: String) = read(headerWaitLine(phoneWaitLine(raw, now)))
        assertEquals("[Model busy]", header("⏳ the free model is busy — retrying in 15s (attempt 2/5)"))
        assertEquals("[Limit reached]", header("⏱️ Rate limited. Waiting 120.0s (attempt 2/3)..."))
        assertEquals("[Limit reached]", header("⏱️ Rate limited. Resets in ~2h 10m. Waiting 600.0s (attempt 2/3)..."))
        assertEquals("[Waiting for the model]", header("⏳ waiting on provider — retrying in 15s (attempt 2/5)"))
        assertEquals("[Waiting for the model]", header("⏳ waiting on synthetic-model — 45s waiting for the first provider event"))
        assertFalse(waitTicks(headerWaitLine(phoneWaitLine("⏳ the free model is busy — retrying in 15s", now)), now))
        assertEquals("[Loading the model · 42%]", header("⏳ loading synthetic-9b into memory — 42% (responses start once the model is loaded)"))
    }

    @Test fun aCountdownHasTheEndTheHeaderWaitsFor() {
        assertEquals(now + 15_000, countdownEnd(phoneWaitLine("⏳ the free model is busy — retrying in 15s", now)))
        assertEquals(null, countdownEnd(phoneWaitLine("⏳ waiting on synthetic-model — 45s waiting for the first provider event", now)))
        assertEquals(null, countdownEnd(phoneWaitLine("⏳ loading synthetic-9b into memory — 42%", now)))
    }

    @Test fun theOtherWaitsHaveTheirOwnShortLines() {
        assertEquals("[No answer from the model. Reconnecting…]", read("⚠ no response from provider in 120s — reconnecting..."))
        assertEquals("[No answer from the model. Reconnecting…]", read("⚠ no output from provider for 900s — reconnecting..."))
        assertEquals("[Switching to the backup model…]", read("↻ model stuck on internal reasoning — switching to fallback provider"))
        assertEquals("[Asking the model to finish its answer…]", read("↻ model returned reasoning with no final answer — asking it to continue (1/3)"))
        assertEquals("[The model is still unavailable.]", read("⏳ Automatic recovery gave up after 5 cycles — the provider is still unavailable."))
    }

    @Test fun aLineBeaconDoesNotKnowStaysAsItIsAndAPlainOneIsNoWait() {
        assertEquals("⏳ Synthetic new wait", phoneWaitLine("⏳ Synthetic new wait (attempt 2/5)"))
        assertEquals("Synthetic warning line", phoneStatusLine("⚠️ Synthetic warning line"))
        assertEquals("Retrying in 8s is a sentence without Hermes' mark", phoneStatusLine("Retrying in 8s is a sentence without Hermes' mark"))
        assertNull(waitStateText("Working", { it }, now))

        val thinking = ChatState(streamId = "r", status = "Thinking")
        val spinner = liveAfterEvent(thinking, "thinking", json("text" to "⠋"), false, LiveAssistantBoundary())
        assertEquals("Thinking", spinner?.status)
    }

    @Test fun mappedWaitSurvivesSaveRestoreAndTheNextEmptyFrame() {
        for (raw in listOf("⏳ waiting on m … press Esc to stop", "⏳ waiting on provider — retrying in 15s (attempt 2/5)")) {
            val phone = phoneWaitLine(raw, now)

            // The state keeps its own deadline: a later restore does not start the countdown again.
            assertEquals(phone, phoneWaitLine(phone, now + 60_000))
            assertTrue(phoneWaitState(phone))
            assertEquals(phone, savedWaitLine(phone))
            assertEquals(phone, statusAfterRestore("Working", json("wait" to phone)))
            val restored = ChatState(streamId = "r", status = phone)
            val cleared = liveAfterEvent(restored, "thinking", json("text" to ""), false, LiveAssistantBoundary())
            assertEquals("Thinking", cleared?.status)
        }
    }

    @Test fun networkWaitStaysShortAcrossReopenAndEndsWhenNetworkReturns() {
        val waiting = "🌐 Waiting for network — can't reach example.com:443. The turn continues by itself when it's back (up to 360 min); press Esc to stop"
        val back = "🌐 Network back after 12s — continuing."
        val limit = "🌐 Network wait limit reached after 360 min — giving up the wait."

        assertTrue(hermesWaitLine(waiting))
        val phone = phoneWaitLine(waiting, now)
        assertEquals("Hermes is waiting for the network", phone)
        assertEquals("Hermes is waiting for the network", phoneStatusLine(waiting))
        assertEquals("[Hermes is waiting for the network]", read(waiting))
        assertFalse(phone.contains("example.com"))
        assertFalse(phone.contains("443"))

        assertEquals(phone, savedWaitLine(phone))
        assertEquals(phone, statusAfterRestore("Working", json("wait" to phone)))
        val waitingState = ChatState(streamId = "r", status = "Thinking")
        val active = checkNotNull(liveAfterEvent(waitingState, "thinking", json("text" to waiting), false, LiveAssistantBoundary()))
        assertEquals("Hermes is waiting for the network", active.status)

        assertEquals("", phoneWaitLine(back, now))
        assertEquals("", phoneStatusLine(back))
        assertEquals("", liveAfterEvent(active, "thinking", json("text" to back), false, LiveAssistantBoundary())?.status)
        assertEquals("Hermes gave up waiting for the network.", phoneWaitLine(limit, now))
        assertEquals("Hermes gave up waiting for the network.", phoneStatusLine(limit))
        assertEquals("[Hermes gave up waiting for the network.]", read(limit))
    }
}
