package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.deferredPickRefusal
import dev.hermes.android.pickFailureLine
import org.junit.Assert.assertEquals
import org.junit.Test

/** Hermes 1.1.0 refuses a model whose provider sign-in expired with provider_reauth_required. */
class H110ModelSignInTest {
    @Test fun theRefusedProviderPickUsesTheExistingSignInLineAndFix() {
        val event = json("error_surface" to json("code" to "provider_reauth_required", "layer" to "provider",
            "retryable" to false, "message" to "Your session expired. Reconnect to resume."))
        assertEquals(MODEL_SIGN_IN_ERROR, nativeErrorCodeText("provider_reauth_required"))
        assertEquals(MODEL_SIGN_IN_ERROR, deferredPickRefusal("provider_reauth_required"))
        assertEquals(MODEL_SIGN_IN_ERROR, pickFailureLine(ApiFailure(4001, "provider_reauth_required")))
        assertEquals(MODEL_SIGN_IN_ERROR, turnErrorHeadline(turnErrorText(event, nowMs = 0)))
        assertEquals(TurnFix.ModelSettings, turnLineFix(event, nowMs = 0))
    }
}
