package dev.hermes.android.data

import dev.hermes.android.core.json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Item 212 (owner, 14 Dec 2026): each failure line under a reply maps to exactly one fix. */
class TurnLineActionTest {
    private fun fix(layer: String = "", code: String = "", retryable: Boolean? = null, notice: String = "", resetsAt: Double? = null): TurnFix? {
        val surface = org.json.JSONObject().put("layer", layer).put("code", code)
        retryable?.let { surface.put("retryable", it) }
        resetsAt?.let { surface.put("resets_at", it) }
        return turnLineFix(json("error_surface" to surface), notice, nowMs = 0)
    }

    @Test fun aRefusedSignInOpensTheProvidersPage() = assertEquals(TurnFix.ModelSettings, fix(layer = "auth", retryable = false))

    @Test fun aChatTooLongForTheModelStartsANewOne() = assertEquals(TurnFix.NewChat, fix(code = "context_overflow", retryable = false))

    @Test fun aRejectedModelPicksAnother() = assertEquals(TurnFix.ChangeModel, fix(code = "model_not_found", retryable = false))

    @Test fun aRetryableFailureSaysTryAgain() = assertEquals(TurnFix.TryAgain, fix(code = "server_error", retryable = true))

    @Test fun aGatewayShutdownWaitsForHermesToComeBack() {
        assertEquals(TurnFix.SendAgain, fix(code = "interpreter_shutdown", retryable = false, notice = "Gateway shutting down. Send your message again once Hermes is back."))
        assertEquals(TurnFix.SendAgain, fix(notice = "Hermes restarted during this reply."))
    }

    @Test fun aTurnThatDidNotCompleteSaysTryAgainWithItsCause() {
        assertEquals(TurnFix.TryAgain, fix(notice = "This turn did not complete. Some actions may already have run; verify their effects before resending."))
        assertEquals(TurnFix.TryAgain, fix(notice = "Your request was not processed. Send it again if you still want me to carry it out."))
    }

    @Test fun aUsedUpLimitOffersSendAtOnlyWhileItsResetIsAheadAndAnUnknownFailureHasNone() {
        assertEquals(TurnFix.SendAt, fix(code = "usage_window", retryable = true, resetsAt = 3_600.0))
        assertNull(fix(code = "usage_window", retryable = true, resetsAt = -1.0))
        assertNull(fix(code = "server_error", retryable = false))
    }

    @Test fun theOneActionCarriesTheOwnersWords() {
        assertEquals("Try again", TurnFix.TryAgain.label)
        assertEquals("Send again", TurnFix.SendAgain.label)
        assertEquals("Send again once Hermes is back", TurnFix.SendAgain.waitingLabel)
        assertEquals("Change model", TurnFix.ChangeModel.label)
        assertEquals("Providers", TurnFix.ModelSettings.label)
        assertEquals("New chat", TurnFix.NewChat.label)
    }

    @Test fun eachFailureCauseMapsToItsOwnGlyph() {
        assertEquals(FailureGlyph.Power, failureGlyph(TurnFix.SendAgain, org.json.JSONObject().put("code", "interpreter_shutdown")))
        assertEquals(FailureGlyph.Connection, failureGlyph(TurnFix.TryAgain, org.json.JSONObject().put("layer", "streaming").put("code", "stream_drop")))
        assertEquals(FailureGlyph.Limit, failureGlyph(TurnFix.SendAt, org.json.JSONObject().put("code", "usage_window")))
        assertEquals(FailureGlyph.Other, failureGlyph(TurnFix.TryAgain, org.json.JSONObject().put("code", "server_error")))
        listOf("connection_error", "network_error", "no_connection", "model_connection_error").forEach { code ->
            assertEquals("$code is not a Hermes error_surface code", FailureGlyph.Other,
                failureGlyph(TurnFix.TryAgain, org.json.JSONObject().put("code", code)))
        }
    }

    @Test fun aWaitingSendAgainIsOnlyForADisconnectedLastFailure() {
        assertTrue(dev.hermes.android.ui.failedTurnWaitingForHermes(connected = false, failedIsLast = true))
        assertFalse("a connected chat must not show the dead waiting label", dev.hermes.android.ui.failedTurnWaitingForHermes(connected = true, failedIsLast = true))
        assertFalse("an older failed line with a later bubble shows no waiting label", dev.hermes.android.ui.failedTurnWaitingForHermes(connected = false, failedIsLast = false))
    }
}
