package dev.hermes.android.turn

import dev.hermes.android.data.LOCAL_MODEL_SERVER_DOWN_ERROR
import dev.hermes.android.data.MODEL_CERTIFICATE_ERROR
import dev.hermes.android.data.retryCanHelp
import dev.hermes.android.data.turnErrorText
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 174, owner 14 Dec 2026: Hermes marks a dead local model server as layer `endpoint` with code `local_runtime_unavailable`
 * (agent/error_surface.py `_REASON_TO_LAYER`). Beacon had no branch for it, so the owner read "Hermes couldn't do that.
 * Try again." The same layer also carries `ssl_cert_verification` (`_TRANSPORT_REASONS` on a custom endpoint) and a plain
 * `timeout`, which keeps its own line.
 */
class LocalModelServerLineTest {
    private fun failed(code: String, layer: String, retryable: Boolean, message: String = code) = JSONObject()
        .put("status", "error").put("outcome", "failed").put("failure_reason", code).put("message", code)
        .put("error_surface", JSONObject().put("layer", layer).put("code", code).put("retryable", retryable)
            .put("provider", "custom").put("model", "example-model").put("message", message))

    private fun line(code: String, layer: String = "endpoint", retryable: Boolean = true) = turnErrorText(failed(code, layer, retryable), 1_000)

    @Test fun aLocalModelServerThatIsDownSaysSoAndOffersTryAgain() {
        assertTrue(line("local_runtime_unavailable").startsWith(LOCAL_MODEL_SERVER_DOWN_ERROR))
        assertTrue("a retry can help once the server is started", retryCanHelp(line("local_runtime_unavailable"), 1_000))
    }

    @Test fun aCertificateThatCannotBeCheckedIsItsOwnLineAndARetryOnlyRepeatsIt() {
        val certificate = line("ssl_cert_verification", retryable = false)
        assertTrue(certificate.startsWith(MODEL_CERTIFICATE_ERROR))
        assertFalse(retryCanHelp(certificate, 1_000))
    }

    /** Hermes marks a plain timeout on the same layer; the timeout line already claimed it and must keep it. */
    @Test fun aTimeoutOnThatEndpointKeepsTheTimeoutLine() {
        val timeout = line("timeout")
        assertTrue("$timeout", timeout.startsWith("The model took too long to answer."))
        assertFalse(timeout.contains(LOCAL_MODEL_SERVER_DOWN_ERROR))
    }
}
