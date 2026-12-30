package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Test
import java.lang.reflect.InvocationTargetException

/** Row 222: an expired sign-in and a provider's refusal offer the fix; transient failures keep Try again. */
class CallFailureActionTest {
    private fun action(reason: String, translatedSignIn: String = CALL_SIGN_IN_EXPIRED, rejections: Collection<String> = emptyList()): String {
        val method = try {
            Class.forName("dev.hermes.android.voice.CallStartDiagnosticsKt").getMethod(
                "callFailureAction", String::class.java, String::class.java, java.util.Collection::class.java)
        } catch (error: ReflectiveOperationException) {
            throw AssertionError("Call failures need a recovery action classifier: ${error.message}", error)
        }
        return try { method.invoke(null, reason, translatedSignIn, rejections).toString() }
        catch (error: InvocationTargetException) { throw error.targetException }
    }

    @Test fun signInExpiredOffersSignInOnly() {
        assertEquals("SignIn", action(CALL_SIGN_IN_EXPIRED))
        assertEquals("SignIn", action("Your sign-in expired. Sign in again to call.", "Votre connexion a expiré."))
    }

    /** Calling again cannot heal a refused key, a model the provider does not take, spent credits or a used-up limit. */
    @Test fun everyProviderRefusalOffersVoiceSettingsOnly() {
        for (provider in listOf("gemini", "grok", "openai")) for (reason in listOf("API key not valid", "model", PROVIDER_MONEY_REFUSAL, PROVIDER_LIMIT_REFUSAL)) {
            val line = providerRejectionMessage(provider, reason)
            assertEquals(line, "VoiceSettings", action(line))
        }
        assertEquals("VoiceSettings", action("Vos crédits Gemini sont épuisés.", rejections = listOf("Vos crédits Gemini sont épuisés.")))
    }

    @Test fun retryableFailureStillOffersRetry() {
        for (provider in listOf("gemini", "grok", "openai")) {
            val line = providerRejectionMessage(provider, "")
            assertEquals(line, "Retry", action(line))
            val overlayReason = dev.hermes.android.assist.callReason(line)
            assertEquals(line, overlayReason?.full)
            assertEquals(dev.hermes.android.assist.LineAction.CallAgain,
                dev.hermes.android.assist.lineAction(dev.hermes.android.assist.OverlayLine.CallFailed, overlayReason))
        }
        assertEquals("Retry", action(CALL_VOICE_NO_ANSWER))
        assertEquals("Retry", action(CALL_HERMES_NO_ANSWER))
    }

}
