package dev.hermes.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.ConnectException

class RefusedTailnetTest {
    @Test fun refusedTailnetIsNotReportedAsAStuckTunnel() {
        val origin = "https://synthetic.tail123.ts.net"
        val up = ReachNetwork("cellular", vpn = true, internetValidated = true)
        try {
            HermesReach.failed(origin, IOException("connect failed", ConnectException("ECONNREFUSED (Connection refused)")))
            assertTrue(origin in HermesReach.refusedOrigins.value)
            assertFalse(tailscaleMayBeStuck(origin, up) && origin !in HermesReach.refusedOrigins.value)
            HermesReach.answered(origin)
            assertFalse(origin in HermesReach.refusedOrigins.value)
            assertTrue(tailscaleMayBeStuck(origin, up))
            assertFalse(tailscaleMayBeStuck(origin, up.copy(vpn = false)))
        } finally { HermesReach.answered(origin) }
    }

    /** 219: Hermes stops while Beacon is connected: Tailscale's own 502 has no JSON, and says so until Hermes answers. */
    @Test fun tailscalesOwn502IsAStoppedHermesUntilHermesAnswers() = asked(tailnet, 502 to null) { client, next ->
        assertTrue(tailnet in HermesReach.refusedOrigins.value && tailnet in HermesReach.origins.value)
        next(200 to "application/json")
        client.nativeRequest("/api/status")
        assertFalse(tailnet in HermesReach.refusedOrigins.value || tailnet in HermesReach.origins.value)
    }

    /** 219: a 502 of Hermes' own (a provider failed) says Hermes runs, and so does one from an address that is not Tailscale's. */
    @Test fun a502OfHermesOwnIsAnAnswer() {
        for ((origin, type) in listOf(tailnet to "application/json", "https://hermes.example.com" to null)) asked(origin, 502 to type) { _, _ ->
            assertFalse("$origin $type", origin in HermesReach.refusedOrigins.value || origin in HermesReach.origins.value)
        }
    }

    private val tailnet = "https://synthetic.tail123.ts.net"

    /** One status request of a signed-in client at [origin], answered with [first] (status and content type); the block changes the next answer. */
    private fun asked(origin: String, first: Pair<Int, String?>, block: suspend (BeaconClient, (Pair<Int, String?>) -> Unit) -> Unit) = runBlocking {
        var answer = first
        val client = BeaconClient(AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(answer.first).message("Synthetic")
                    .apply { answer.second?.let { header("Content-Type", it) } }.body("{}".toResponseBody(null)).build()
            }
        }
        try {
            try { client.nativeRequest("/api/status") } catch (error: ApiFailure) { assertEquals(502, error.status) }
            block(client) { answer = it }
        } finally { client.closeNative(); HermesReach.answered(origin) }
    }

    @Test fun aLaterFailureThatIsNotARefusalClearsTheRefusedMark() {
        val origin = "https://synthetic.tail123.ts.net"
        try {
            HermesReach.failed(origin, IOException("connect failed", ConnectException("ECONNREFUSED (Connection refused)")))
            assertTrue(origin in HermesReach.refusedOrigins.value)
            HermesReach.failed(origin, IOException("connect failed", ConnectException("No route to host")))
            assertFalse(origin in HermesReach.refusedOrigins.value)
        } finally { HermesReach.answered(origin) }
    }
}
