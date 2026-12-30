package dev.hermes.android.data

import dev.hermes.android.push.keepConnectedDropConnections
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** 184: every background action built its own OkHttp client and paid a fresh TCP and TLS handshake right after the link was used. */
class BackgroundConnectionPoolTest {
    private val origin = "https://pool-fixture.example.test"

    private fun client() = BeaconClient(AuthContext(origin, emptyList(), owner = "owner", profile = "default", backend = "hermes-dashboard"), null, persistContext = false)

    /** Two clients as `clientFor()` builds them: one pool, so the second read finds the first's connection instead of a handshake. */
    @Test fun twoBackgroundClientsShareOneConnectionPool() {
        val first = client()
        val second = client()
        try {
            assertSame("a preview, a reply and a call invite share the link's pool", first.http.connectionPool, second.http.connectionPool)
        } finally {
            first.closeNative()
            second.closeNative()
        }
    }

    /** Keep connected drops its dead connection on a lost link; with one pool, that is the connection every background read would reuse. */
    @Test fun keepConnectedDropEmptiesThePoolEveryBackgroundClientUses() = runBlocking {
        val server = MockWebServer().apply {
            enqueue(MockResponse().setBody("""{"overall":"ok"}"""))
            start()
        }
        val first = client()
        val second = client()
        try {
            first.http.newCall(Request.Builder().url(server.url("/api/status")).build()).execute().use { it.body?.string() }
            assertTrue("the answer left a connection pooled", second.http.connectionPool.connectionCount() >= 1)

            keepConnectedDropConnections(first)

            assertEquals("a lost link drops it for every background client", 0, second.http.connectionPool.connectionCount())
        } finally {
            first.closeNative()
            second.closeNative()
            server.shutdown()
        }
    }
}
