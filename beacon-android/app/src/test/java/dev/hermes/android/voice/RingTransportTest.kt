package dev.hermes.android.voice

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Root review, pass 6 (Should 2): the ring's read carries a bound of its own (b54c13ea), and that bound is OkHttp's call timeout —
 * it spans DNS, connect, the server's answer and the last byte of the body, so a read still in readResponseHeaders twelve seconds
 * in was not a read this transport made. These hold the dialer's [ringTransport] to both halves: the client it builds is the empty
 * pooled one with the 8 s call, and a server that never sends headers ends that client's read at 8 s on OkHttp's own timeout rather
 * than when a coroutine around it is cancelled.
 */
class RingTransportTest {
    private val origin = "https://ring-transport.example.test"

    @Test fun theRingsTransportIsTheEmptyPooledClientWithItsOwnEightSecondCall() {
        val built = OkHttpClient.Builder().also(ringTransport).build()
        assertEquals("the ring's call is bounded from DNS to the last byte", 8_000, built.callTimeoutMillis)

        // An empty pool keeps nothing, so no other request's connection is shared with this read (every held poll would put one there).
        val server = MockWebServer().apply { enqueue(MockResponse().setBody("{}")); start() }
        try {
            built.newCall(Request.Builder().url(server.url("/api/plugins/beacon/mobile/calls")).build())
                .execute().use { it.body?.string() }
            assertEquals("the ring's transport keeps no connection after its call", 0, built.connectionPool.connectionCount())
        } finally { server.shutdown() }
    }

    @Test(timeout = 60_000) fun aReadTheServerNeverAnswersEndsOnOkHttpTimeoutAtEightSeconds() = runBlocking {
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE)
            }
            start()
        }
        val client = BeaconClient(AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            ringTransport(builder)
            builder.addInterceptor { chain ->
                val original = chain.request()
                chain.proceed(original.newBuilder().url(
                    server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build(),
                ).build())
            }
        }
        val started = System.nanoTime()
        try {
            val failure = runCatching { client.get("/api/plugins/beacon/mobile/calls", mapOf("profile" to "default", "limit" to "10")) }
                .exceptionOrNull()
            val tookMs = (System.nanoTime() - started) / 1_000_000
            println("RING_TRANSPORT_READ took_ms=$tookMs failure=${failure?.let { "${it::class.java.name}: ${it.message}" }}")
            assertNotNull("a read no server answers must fail, not return", failure)
            assertTrue("the read was answered with an error status instead of being cut by the call timeout", failure !is ApiFailure)
            assertTrue("the 8 s call bound ended the read (took $tookMs ms)", tookMs in 7_000..9_500)
            assertTrue("the read failed on a transport cancel, not on an answer: ${failure!!::class.java.name}: ${failure.message}",
                generateSequence(failure as Throwable?) { it.cause }.any {
                    it is IOException && listOf("timeout", "canceled", "socket closed").any { word ->
                        (it.message ?: it::class.java.simpleName).lowercase().contains(word)
                    }
                })
        } finally { client.closeNative(); server.shutdown() }
    }
}
