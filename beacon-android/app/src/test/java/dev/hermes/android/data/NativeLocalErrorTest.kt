package dev.hermes.android.data

import dev.hermes.android.ui.ActionForm
import dev.hermes.android.ui.Field
import dev.hermes.android.ui.FieldType
import dev.hermes.android.ui.formBody
import org.junit.Assert.*
import org.junit.Test

class NativeLocalErrorTest {
    @Test fun localConversationRefusalsKeepTheirRecoveryInstructions() {
        for (message in listOf(
            "Stop the reply before deleting this chat.",
            "End the call before changing this chat.",
        )) assertEquals(message, appErrorText(IllegalArgumentException(message)))
        assertEquals("Hermes couldn't do that. Try again.", appErrorText(IllegalArgumentException("Stop the worker at C:/private/account")))
    }

    /** Row 372: Hermes' learning page answers a changed note with its own internal words. */
    @Test fun aNoteChangedUnderTheLearningPageReadsPlainly() {
        assertEquals("This item changed. Refresh and try again.", refusalReason(ApiFailure(400, "memory node id is stale \u2014 refresh the graph")))
    }

    @Test fun projectFilingRefusalsKeepTheirRecoveryInstructions() {
        for (message in listOf("Link a computer folder first.", "Refresh Projects first.", "Couldn't confirm the folder. Try again."))
            assertEquals(message, appErrorText(IllegalArgumentException(message)))
    }

    @Test fun aFormsLostAnswerIsNotToldToTryAgainAndOneThatNeverLeftIs() {
        val unconfirmed = "Hermes didn't confirm. Refresh to check."
        val refused = java.net.ConnectException("Failed to connect to hermes.example")
        assertEquals(unconfirmed, formErrorText(java.net.SocketException("Connection reset"), "/api/crons/create"))
        assertEquals(APP_CONNECTION_ERROR, formErrorText(refused, "/api/crons/create"))
        assertEquals(unconfirmed, formErrorText(refused, "/api/session/branch"))
    }

    /** J6a (25 Dec): the ticket's sign is on the failure the answer always was, so a caller reads its own class and status and only the door is new. */
    @Test fun aTicketNeverGivenIsTheDoorAndAnAnswerAfterTheCreateWentIsNot() {
        // Every answer of the ticket itself: a page, and a status that is not one of the four with a road of their own.
        assertTrue("a page", answeredBeforeHermes(CanonicalTicketNotJson(java.io.IOException("not JSON"))))
        for (status in listOf(200, 500, 502, 503, 504)) assertTrue("a ticket answered $status", answeredBeforeHermes(ApiFailure(status, "Synthetic door", noTicket = true)))
        assertTrue("wrapped by the link's own retry", answeredBeforeHermes(java.io.IOException("wrapped", ApiFailure(503, "Canonical gateway unavailable", plugin = true, noTicket = true))))
        assertFalse("a 502 an RPC answered after the create went is Hermes talking, not the door (N3)", answeredBeforeHermes(ApiFailure(502, "Bad Gateway", plugin = true)))
        assertFalse("nor a 504", answeredBeforeHermes(ApiFailure(504, "Hermes is busy. Try again in a moment; your draft is kept.")))
        assertFalse("a refusal at the socket has its own repair", answeredBeforeHermes(NativeAdmissionRefused(403, java.io.IOException("Expected HTTP 101 response but was '403'"), 40)))
        assertFalse("a lost answer may have made the chat", answeredBeforeHermes(java.io.IOException(NATIVE_OUTCOME_UNKNOWN, ApiFailure(502, "Bad Gateway", noTicket = true))))
        assertFalse("nothing answered", answeredBeforeHermes(java.net.ConnectException("Failed to connect")))
    }

    /** J6a: the ticket's answer says what it said before - Hermes' own 5xx keeps its class, status and line, and a page is the connection's. */
    @Test fun aTicketNeverGivenKeepsTheFailureItsAnswerWas() {
        val gone = ApiFailure(503, "Canonical gateway unavailable", plugin = true, noTicket = true)
        assertEquals(503, gone.status)
        assertEquals("Hermes is reconnecting. Try again in a moment.", appErrorText(gone))
        assertEquals("Hermes is busy. Wait a moment and try again.", appErrorText(ApiFailure(503, "Canonical gateway busy", plugin = true, noTicket = true)))
        assertEquals("Hermes couldn't do that. Try again.", appErrorText(ApiFailure(500, "Internal Server Error", plugin = true, noTicket = true)))
        assertEquals(APP_CONNECTION_ERROR, appErrorText(CanonicalTicketNotJson(java.io.IOException("not JSON"))))
    }

    /**
     * J7 (25 Dec): on the real Hermes, Tailscale Serve answered the plugin's socket upgrade with 502 while Hermes was stopped, and the app said Hermes
     * refuses the connection. A socket turned away at the door says the line its own status says, the same line a ticket answered that status says; only
     * a 403 (the plugin itself refusing this profile) keeps the door's own words, 429 the busy line and 401 the sign-in's.
     */
    @Test fun aSocketTurnedAwayAtTheDoorSaysTheLineItsStatusSays() {
        for (status in listOf(500, 502, 503, 504)) {
            val refused = NativeAdmissionRefused(status, java.io.IOException("upgrade"), 40)
            assertEquals("$status reads as a ticket answered $status", apiFailureText(status, ""), appErrorText(refused))
            assertNotEquals("$status is no refusal of the chat", APP_REFUSED_ERROR, appErrorText(refused))
        }
        assertEquals("Hermes is reconnecting. Try again in a moment.", appErrorText(NativeAdmissionRefused(502, java.io.IOException("upgrade"), 4_000)))
        assertEquals(apiFailureText(429, ""), appErrorText(NativeAdmissionRefused(429, java.io.IOException("upgrade"), 40)))
        assertEquals(apiFailureText(401, ""), appErrorText(NativeAdmissionRefused(401, java.io.IOException("upgrade"), 40)))
        assertEquals(APP_REFUSED_ERROR, appErrorText(NativeAdmissionRefused(403, java.net.ProtocolException("Expected HTTP 101 response but was '403'"), 20)))
        // The time a refusal took no longer decides its words: a proxy in front of Hermes answers as quickly as the plugin does.
        assertEquals(appErrorText(NativeAdmissionRefused(503, java.io.IOException("upgrade"), 40)),
            appErrorText(NativeAdmissionRefused(503, java.io.IOException("upgrade"), 4_000)))
    }

    /**
     * J7 (25 Dec): the no-answer neighbours - the ticket cut or timed out, the upgrade cut, fifteen seconds of silence - reached nothing of the request
     * either, but they have no words of their own. The sign rides on the failure itself as a suppressed marker ([markGotNoAnswer]), so the failure keeps
     * its class (J6a) and the words stay the link's, and a wrapper or a copy that carries it still finds it.
     */
    @Test fun anAdmissionThatGotNoAnswerIsSignedAndKeepsTheConnectionsWords() {
        val cut = java.io.EOFException("upgrade cut").also(::markGotNoAnswer)
        assertTrue("the upgrade was cut with no answer", admissionGotNoAnswer(cut))
        assertEquals("the failure keeps its own class", java.io.EOFException::class.java, cut.javaClass)
        assertEquals("and the link's own words", "upgrade cut", cut.message)
        markGotNoAnswer(cut)
        assertEquals("an admission that already carries the sign gets no second one", 1, cut.suppressed.count { it is NativeAdmissionUnanswered })
        assertEquals("no answer is the connection's own line, as it always was", APP_CONNECTION_ERROR, appErrorText(cut))
        assertTrue("wrapped by the link's own step", admissionGotNoAnswer(java.io.IOException("Native connection admission timed out", cut)))
        assertTrue("or copied with it as the cause, as a coroutine may", admissionGotNoAnswer(
            java.io.IOException("Native connection admission timed out", java.io.IOException("admission step", cut))))
        assertFalse("an answer is no silence", admissionGotNoAnswer(java.io.IOException("Native connection interrupted",
            NativeAdmissionRefused(502, java.io.IOException("upgrade"), 4_000))))
        assertFalse(admissionGotNoAnswer(ApiFailure(502, "Bad Gateway", plugin = true)))
        assertFalse("a link that found Hermes absent has its own way back", admissionGotNoAnswer(java.net.ConnectException("Failed to connect")))
        // What the sign is made of: a plain link failure, never one that already says something.
        assertTrue(admissionUnanswered(java.net.SocketTimeoutException("timeout")))
        assertTrue(admissionUnanswered(java.io.IOException("Native connection admission timed out")))
        assertFalse(admissionUnanswered(java.net.ConnectException("Failed to connect to hermes.example")))
        assertFalse(admissionUnanswered(ApiFailure(502, "Bad Gateway", plugin = true)))
        assertFalse(admissionUnanswered(NativeAdmissionRefused(502, java.io.IOException("upgrade"), 40)))
        assertFalse(admissionUnanswered(CanonicalTicketNotJson(java.io.IOException("not JSON"))))
        assertFalse("a sign-in that could not refresh still says so", admissionUnanswered(SignInRefreshSlow()))
    }

    @Test fun webAccessOnMapsToItsSentenceAndANormal401StillSignsIn() {
        val sentence = "Turn off Web access in Hermes on your computer, then Beacon connects."
        assertEquals(sentence, nativeErrorCodeText("web_access_on"))
        assertEquals(sentence, apiFailureText(503, "web_access_on"))
        assertTrue(ErrorStrings.contains(sentence))
        assertEquals(SIGN_IN_AGAIN_ERROR, apiFailureText(401, "Verified native session required"))
    }

    @Test fun requiredChoiceExplainsTheMissingFieldAndOptionalBlankStillSaves() {
        val field = Field("advanced.service_tier", "Service tier", FieldType.CHOICE, required = true, options = listOf("", "priority"))
        val form = ActionForm("Choice", "", listOf(field), values = mapOf(field.key to ""))
        val failure = runCatching { formBody(form) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
        assertEquals("Enter Service tier.", appErrorText(requireNotNull(failure)))
        val body = formBody(form.copy(fields = listOf(field.copy(required = false))))
        assertEquals("", body.getJSONObject("advanced").getString("service_tier"))
    }
}
