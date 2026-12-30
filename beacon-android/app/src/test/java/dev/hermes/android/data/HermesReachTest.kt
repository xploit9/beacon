package dev.hermes.android.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.TimeUnit

/** Owner, 4 Nov 2026: Tailscale dropped and the app never said Hermes was out of reach. */
class HermesReachTest {
    private val origin = "https://reach-fixture.example.test"

    @Test fun aPendingStatusFailureCannotUndoANewerAnswer() = runBlocking {
        val origin = "https://stale-probe.example.test"
        val started = CompletableDeferred<Unit>()
        val fail = CompletableDeferred<Unit>()
        val probe = checkNotNull(HermesReach.suspect(origin) { started.complete(Unit); fail.await(); false })
        try {
            withTimeout(3_000) {
                started.await()
                HermesReach.answered(origin)
                fail.complete(Unit)
                probe.join()
            }
            assertFalse("a newer answer settled reach while the probe was pending", origin in HermesReach.origins.value)
        } finally { probe.cancel(); HermesReach.answered(origin) }
    }

    @Test fun aRequestThatCannotConnectMarksHermesUnreachableUntilItAnswers() {
        HermesReach.failed(origin, java.net.ConnectException("Failed to connect"))
        assertTrue(origin in HermesReach.origins.value)
        HermesReach.answered(origin)
        assertFalse(origin in HermesReach.origins.value)
    }

    @Test fun aFailureAfterTheRequestLeftThePhoneIsNotUnreachable() {
        // A reply that timed out or a Hermes error says Hermes is there; only a connection that never opened counts.
        HermesReach.failed(origin, java.net.SocketTimeoutException("timeout"))
        HermesReach.failed(origin, ApiFailure(500, "Hermes failed"))
        assertFalse(origin in HermesReach.origins.value)
        HermesReach.failed(origin, java.io.IOException("Native connection interrupted", java.net.NoRouteToHostException("No route to host")))
        assertTrue(origin in HermesReach.origins.value)
        HermesReach.answered(origin)
    }

    /** A client for [origin] whose requests all go to [server] (the auth origin keys HermesReach, the server answers). */
    private fun clientFor(origin: String, server: MockWebServer) = BeaconClient(AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
        builder.addInterceptor { chain ->
            val original = chain.request()
            chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()).build())
        }
    }

    /**
     * tailnet-129 (owner, 1 Dec 2026): when the phone's Tailscale freezes, Hermes answers nothing at all, while the phone's internet still works. The
     * next request is enough for the app to say Hermes can't be reached, within about 5 s of it (not after a 15 s connect or a 60 s read timeout).
     */
    @Test(timeout = 30_000) fun aSilentHermesIsOutOfReachWithinAboutFiveSecondsOfTheNextRequest() = runBlocking {
        val silent = "https://silent-hermes.example.test"
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE) }
            start()
        }
        val client = clientFor(silent, server)
        val started = System.nanoTime()
        val request = launch(Dispatchers.IO) { runCatching { client.get("/api/session", mapOf("session_id" to "synthetic-chat")) } }
        try {
            val marked = withTimeoutOrNull(9_000) { HermesReach.origins.first { silent in it } } != null
            val tookMs = (System.nanoTime() - started) / 1_000_000
            println("SILENT_HERMES marked=$marked took_ms=$tookMs")
            assertTrue("a silent Hermes is out of reach within about 5 s (took $tookMs ms)", marked && tookMs <= 7_000)
        } finally { request.cancel(); client.closeNative(); server.shutdown(); HermesReach.answered(silent) }
    }

    /** A phone on one HTTP/2 line through [proxy], whose link can go silent without closing anything. */
    private fun sharedLine(origin: String, proxy: dev.hermes.android.push.StallProxy) =
        BeaconClient(AuthContext(origin, emptyList(), "owner", "default", backend = "hermes-dashboard"), null) { builder ->
            builder.protocols(listOf(okhttp3.Protocol.H2_PRIOR_KNOWLEDGE)).connectionPool(okhttp3.ConnectionPool(5, 60, TimeUnit.SECONDS))
            builder.addInterceptor { chain ->
                chain.proceed(chain.request().newBuilder().url(chain.request().url.newBuilder().scheme("http").host("127.0.0.1").port(proxy.port).build()).build())
            }
        }
    private fun h2Server(answer: (RecordedRequest) -> MockResponse) = MockWebServer().apply {
        protocols = listOf(okhttp3.Protocol.H2_PRIOR_KNOWLEDGE)
        dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = answer(request) }
        start()
    }
    private fun proxyFor(server: MockWebServer) =
        dev.hermes.android.push.StallProxy(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), server.port))

    /** 28 Dec, live: five seconds without a network, and for two minutes every request of the chat went into the line that had died. */
    @Test(timeout = 40_000) fun aDeadSharedLineIsReplacedInSecondsAlsoWhileHermesCountsAsOutOfReach() = runBlocking {
        for (out in listOf(false, true)) {
            val origin = "https://dead-line-$out.example.test"
            val server = h2Server { MockResponse().setBody("{}") }
            val proxy = proxyFor(server); val client = sharedLine(origin, proxy)
            try {
                client.nativeGet("/api/sessions/synthetic-chat")
                assertTrue("one line", proxy.accepted.get() == 1)
                proxy.up = false; proxy.up = true
                if (out) HermesReach.failed(origin, java.net.ConnectException("synthetic"))
                val started = System.nanoTime()
                // The second one joins the first on the dead line.
                val both = listOf("first", "second").map { id -> launch(Dispatchers.IO) { client.nativeGet("/api/sessions/$id") } }
                both.forEach { it.join() }
                val tookMs = (System.nanoTime() - started) / 1_000_000
                assertFalse("both were answered", both.any { it.isCancelled })
                assertTrue("answered on a new line within seconds (took $tookMs ms)", tookMs < 10_000)
            } finally { client.closeNative(); proxy.close(); server.shutdown(); HermesReach.answered(origin) }
        }
    }

    @Test(timeout = 15_000) fun aProbeDoesNotOpenASharedStatusConnectionForAnEmptyPool() = runBlocking {
        val origin = "https://empty-line.example.test"
        val server = h2Server { MockResponse().setBody("{}") }
        val proxy = proxyFor(server); val client = sharedLine(origin, proxy)
        try {
            assertEquals(0, client.http.connectionPool.connectionCount())
            checkNotNull(client.suspectReach(client.stallPermit())).join()
            assertEquals(1, server.requestCount)
        } finally { client.closeNative(); proxy.close(); server.shutdown(); HermesReach.answered(origin) }
    }

    @Test(timeout = 25_000) fun bytesOfASlowDownloadKeepItsLineWhenTheSharedStatusIsHeld() = runBlocking {
        val origin = "https://moving-download.example.test"
        val statuses = java.util.concurrent.atomic.AtomicInteger()
        val server = h2Server { request ->
            when (request.requestUrl!!.encodedPath) {
                "/api/fs/download" -> MockResponse().setBody("x".repeat(36_000)).throttleBody(2_000, 400, TimeUnit.MILLISECONDS)
                "/api/status" -> MockResponse().setBody("{}").apply {
                    statuses.incrementAndGet()
                    if (request.sequenceNumber > 0) setHeadersDelay(6, TimeUnit.SECONDS)
                }
                else -> MockResponse().setBody("{}")
            }
        }
        val proxy = proxyFor(server); val client = sharedLine(origin, proxy)
        try {
            val firstByte = kotlinx.coroutines.CompletableDeferred<Unit>()
            val output = object : java.io.ByteArrayOutputStream() {
                override fun write(buffer: ByteArray, offset: Int, count: Int) {
                    super.write(buffer, offset, count)
                    firstByte.complete(Unit)
                }
            }
            val transfer = async { client.copyTo("/api/fs/download", output) }
            firstByte.await()
            val probe = client.suspectReach(client.stallPermit())
            checkNotNull(probe).join()
            assertEquals(2, statuses.get())
            assertEquals(36_000L, transfer.await())
        } finally { client.closeNative(); proxy.close(); server.shutdown(); HermesReach.answered(origin) }
    }

    @Test(timeout = 20_000) fun aSlowFileSinkDoesNotMakeAMovingDownloadADeadLine() = runBlocking {
        val origin = "https://slow-file-sink.example.test"
        val server = h2Server { request ->
            when (request.requestUrl!!.encodedPath) {
                "/api/fs/download" -> MockResponse().setBody("x".repeat(400_000)).throttleBody(8_192, 50, TimeUnit.MILLISECONDS)
                "/api/status" -> MockResponse().setBody("{}").apply { if (request.sequenceNumber > 0) setHeadersDelay(6, TimeUnit.SECONDS) }
                else -> MockResponse().setBody("{}")
            }
        }
        val proxy = proxyFor(server); val client = sharedLine(origin, proxy)
        val first = CompletableDeferred<Unit>()
        val release = java.util.concurrent.CountDownLatch(1)
        val output = object : java.io.OutputStream() {
            override fun write(b: Int) = error("expected buffered copy")
            override fun write(b: ByteArray, off: Int, len: Int) {
                if (first.complete(Unit)) check(release.await(10, TimeUnit.SECONDS))
            }
        }
        try {
            val transfer = async { client.copyTo("/api/fs/download", output, query = mapOf("wait" to "1")) }
            first.await()
            try {
                checkNotNull(client.suspectReach(client.stallPermit())).join()
                client.nativeGet("/api/sessions/synthetic-chat")
                assertEquals("still using the first line plus the probe", 2, proxy.accepted.get())
            } finally { release.countDown() }
            assertEquals(400_000L, transfer.await())
        } finally { release.countDown(); client.closeNative(); proxy.close(); server.shutdown(); HermesReach.answered(origin) }
    }

    /** A slow answer keeps its line while a separate status stream answers. */
    @Test(timeout = 40_000) fun aSlowAnswerKeepsItsLineWhenItsStatusAnswers() = runBlocking {
        val origin = "https://busy-line.example.test"
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val server = h2Server { request ->
            val path = request.requestUrl!!.encodedPath
            if (path != "/api/status") { asked += path; Thread.sleep(6_000) }
            MockResponse().setBody("{}")
        }
        val proxy = proxyFor(server); val client = sharedLine(origin, proxy)
        try {
            client.nativeGet("/api/sessions/synthetic-chat")
            assertTrue("the slow answer came on the one shared line", asked.size == 1 && proxy.accepted.get() == 2)
        } finally { client.closeNative(); proxy.close(); server.shutdown(); HermesReach.answered(origin) }
    }

    /** tailnet-129: a request Hermes is slow to answer (a long tool) says nothing about the link while Hermes still answers its status at once. */
    @Test(timeout = 30_000) fun aSlowAnswerFromAHermesThatStillAnswersIsNeverOutOfReach() = runBlocking {
        val slow = "https://slow-hermes.example.test"
        val server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    if (request.requestUrl!!.encodedPath == "/api/status") MockResponse().setBody("{\"overall\":\"ok\"}")
                    else MockResponse().setBody("{}").setHeadersDelay(8, TimeUnit.SECONDS)
            }
            start()
        }
        val client = clientFor(slow, server)
        val request = launch(Dispatchers.IO) { runCatching { client.get("/api/session", mapOf("session_id" to "synthetic-chat")) } }
        try {
            delay(7_000)
            assertFalse("Hermes answers, only slowly: it is reachable", slow in HermesReach.origins.value)
        } finally { request.cancel(); client.closeNative(); server.shutdown(); HermesReach.answered(slow) }
    }
}
