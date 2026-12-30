package dev.hermes.android.push

import dev.hermes.android.data.ApiFailure
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Protocol
import okhttp3.ConnectionPool
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.Closeable
import java.io.InputStream
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A loopback TCP relay whose link can drop. A connection that is open when the link drops goes silent for good: its bytes vanish
 * and nothing is closed, as with a phone path that stalls (no reset ever arrives). A connection opened while the link is down waits
 * and goes through once it is back, as a retried TCP handshake does.
 */
internal class StallProxy(private val target: InetSocketAddress) : Closeable {
    private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val relays = CopyOnWriteArrayList<Relay>()
    val accepted = AtomicInteger()
    val port: Int get() = listener.localPort
    @Volatile var up = true
        set(value) { field = value; if (!value) relays.forEach { it.dead = true } }

    init { thread(isDaemon = true, name = "stall-proxy-accept") { acceptLoop() } }

    private fun acceptLoop() {
        while (!listener.isClosed) {
            val client = try { listener.accept() } catch (_: Exception) { return }
            val relay = Relay(client)
            relays += relay
            accepted.incrementAndGet()
            thread(isDaemon = true, name = "stall-proxy-relay") { relay.run() }
        }
    }

    private inner class Relay(val client: Socket) {
        @Volatile var dead = false
        @Volatile private var upstream: Socket? = null
        val held get() = upstream == null

        fun run() {
            while (!up && !client.isClosed && !listener.isClosed) Thread.sleep(10)
            if (client.isClosed || listener.isClosed) return
            val server = try { Socket(target.address, target.port) } catch (_: Exception) { close(); return }
            upstream = server
            thread(isDaemon = true, name = "stall-proxy-up") { pump(client.getInputStream(), server.getOutputStream(), fromClient = true) }
            pump(server.getInputStream(), client.getOutputStream(), fromClient = false)
        }

        private fun pump(input: InputStream, output: OutputStream, fromClient: Boolean) {
            val buffer = ByteArray(16 * 1024)
            try {
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    if (dead) continue
                    output.write(buffer, 0, n)
                    output.flush()
                }
            } catch (_: Exception) { }
            // The phone closing its socket ends the relay; on a dead link nothing from the server side ever reaches the phone.
            if (fromClient || !dead) close()
        }

        fun close() { runCatching { client.close() }; runCatching { upstream?.close() } }
    }

    /** The phone gave up the tries it made while the link was down, so their connections end here instead of landing late. */
    fun dropHeld() = relays.forEach { if (it.held) it.close() }

    override fun close() { listener.close(); relays.forEach { it.close() } }
}

class KeepConnectedStallTest {
    private companion object {
        const val ANSWER_MILLIS = 20_000L
        const val STALL_MILLIS = 1_000L
    }

    private val origin = "https://native.example"
    private val profiles = listOf("default")

    /** Hermes' events route in miniature: a waiting poll is held [holdMillis] (25 s on Hermes), a no-wait poll answers at once. */
    private fun server(holdMillis: Long, protocol: Protocol = Protocol.H2_PRIOR_KNOWLEDGE, waits: MutableList<Int> = CopyOnWriteArrayList()) = MockWebServer().apply {
        protocols = if (protocol == Protocol.H2_PRIOR_KNOWLEDGE) listOf(Protocol.H2_PRIOR_KNOWLEDGE) else listOf(Protocol.HTTP_1_1)
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val after = request.requestUrl?.queryParameter("after")?.toLongOrNull() ?: 0L
                val wait = request.requestUrl?.queryParameter("wait")?.toIntOrNull() ?: 0
                waits += wait
                if (wait > 0) Thread.sleep(holdMillis)
                return MockResponse().setBody("""{"events":[],"next_cursor":$after}""")
            }
        }
        start()
    }

    private fun proxyFor(server: MockWebServer) = StallProxy(InetSocketAddress(InetAddress.getLoopbackAddress(), server.port))

    private fun client(proxy: StallProxy, protocol: Protocol = Protocol.H2_PRIOR_KNOWLEDGE): BeaconClient =
        BeaconClient(AuthContext(origin, emptyList(), owner = "owner", profile = "default", backend = "hermes-dashboard"), null, persistContext = false) { builder ->
            builder.protocols(if (protocol == Protocol.H2_PRIOR_KNOWLEDGE) listOf(Protocol.H2_PRIOR_KNOWLEDGE) else listOf(Protocol.HTTP_1_1))
            // These scenarios follow one connection the phone keeps. The shared client's 4 s idle drop is Hermes' keep-alive rule,
            // not this scenario's: on a loaded host a pause between tries could evict the silent connection and fake a recovery.
            builder.connectionPool(ConnectionPool(5, 60, TimeUnit.SECONDS))
            builder.addInterceptor { chain ->
                val request = chain.request()
                chain.proceed(request.newBuilder().url(request.url.newBuilder().scheme("http").host("127.0.0.1").port(proxy.port).build()).build())
            }
        }

    private fun cursors() = mutableMapOf<String, String>().let { values ->
        KeepConnectedCursors({ values[it] }, { key, value -> values[key] = value; true }).apply { reset(origin, "owner", "default", 0) }
    }

    /** The first request of a test process loads OkHttp, over a second on a loaded PC. The cases below time the app, not that. */
    @Before fun warmUp() = runBlocking<Unit> {
        val server = server(holdMillis = 0)
        val proxy = proxyFor(server)
        val client = client(proxy)
        try { keepConnectedEvents(client, "default", profiles, 0, 0, 20_000) } finally { client.closeNative(); proxy.close(); server.shutdown() }
    }

    @Test fun aTimedOutHttp2PollLeavesItsDeadConnectionPooledUntilItIsDropped() = runBlocking<Unit> {
        for (protocol in listOf(Protocol.H2_PRIOR_KNOWLEDGE, Protocol.HTTP_1_1)) {
            val server = server(holdMillis = 100, protocol)
            val proxy = proxyFor(server)
            val client = client(proxy, protocol)
            try {
                suspend fun page(timeoutMillis: Long = ANSWER_MILLIS) = runCatching { keepConnectedEvents(client, "default", profiles, 0, 1, timeoutMillis) }
                assertTrue("$protocol baseline", page().isSuccess)
                assertEquals(1, proxy.accepted.get())
                proxy.up = false
                val stalled = page(STALL_MILLIS).exceptionOrNull()
                assertTrue("$protocol: a stalled poll ends in a timeout, got $stalled", stalled is InterruptedIOException)
                proxy.up = true
                val served = server.requestCount
                val retry = page(if (protocol == Protocol.H2_PRIOR_KNOWLEDGE) STALL_MILLIS else ANSWER_MILLIS)
                if (protocol == Protocol.H2_PRIOR_KNOWLEDGE) {
                    // HTTP/2 cancels a timed-out call with RST_STREAM only; OkHttp still counts the silent connection healthy and reuses it.
                    assertTrue("HTTP/2 retry rides the dead connection", retry.exceptionOrNull() is InterruptedIOException)
                    assertEquals("no new connection", 1, proxy.accepted.get())
                    assertEquals("the retry never reached Hermes", served, server.requestCount)
                    keepConnectedDropConnections(client)
                    assertTrue("after dropping it a fresh connection answers", page().isSuccess)
                    assertEquals(2, proxy.accepted.get())
                } else {
                    // Negative control: HTTP/1.1 closes a cancelled call's socket, so its retry opens a fresh connection by itself.
                    assertTrue("HTTP/1.1 retry answers, got ${retry.exceptionOrNull()}", retry.isSuccess)
                    assertEquals(2, proxy.accepted.get())
                }
            } finally {
                client.closeNative()
                proxy.close()
                server.shutdown()
            }
        }
    }

    /**
     * The owner's case end to end over HTTP/2: the request is the service's own ([keepConnectedEvents]) and each poller is wired as
     * the service wires it; a network change makes a new client and poller, as `restartPoll` does. Hermes holds a waiting poll 2 s (25 s).
     * A try gives up after [ANSWER_MILLIS] while the link is up, so a loaded PC is not taken for a stall, and after [STALL_MILLIS] once
     * it is down. Backoff waits are skipped on the pollers' clock instead of slept; network waits are real.
     */
    private inner class Rig(private val dropConnections: Boolean) : Closeable {
        private val waits = CopyOnWriteArrayList<Int>()
        val server = server(holdMillis = 2_000, waits = waits)
        val proxy = proxyFor(server)
        private val cursors = cursors()
        private val clients = mutableListOf<BeaconClient>()
        private val clientOf = mutableMapOf<KeepConnectedPoller, BeaconClient>()
        private var skipped = 0L
        private var tryMillis = ANSWER_MILLIS
        val reasons = mutableListOf<String>()
        val delays = mutableListOf<Long>()

        private fun now() = System.nanoTime() / 1_000_000 + skipped

        fun linkDown() { proxy.up = false; tryMillis = STALL_MILLIS }

        /** From here a try has the time to be answered; the link itself returns with [proxy]'s `up`. */
        fun awaitAnswers() { tryMillis = ANSWER_MILLIS }

        fun poller(): KeepConnectedPoller {
            val client = client(proxy).also { clients += it }
            return KeepConnectedPoller(
                origin = origin,
                owner = "owner",
                cursors = cursors,
                profiles = { profiles },
                signedInProfile = { "default" },
                nowMillis = ::now,
                poll = { profile, after -> keepConnectedEvents(client, profile, profiles, after, KEEP_CONNECTED_LONG_POLL_SECONDS, tryMillis) },
                onEvent = { _, _ -> },
                probe = { profile, after -> keepConnectedEvents(client, profile, profiles, after, 0, tryMillis) },
                onLinkFailure = { if (dropConnections) keepConnectedDropConnections(client) },
            ).also { clientOf[it] = client }
        }

        /** What the service's loop does when a network appears under the VPN or the owner unlocks while reconnecting. */
        fun nudge(poller: KeepConnectedPoller) {
            keepConnectedDropConnections(clientOf.getValue(poller))
            poller.retryNow()
        }

        /** One turn of the service loop; a backoff is recorded and, unless [wait] is false, skipped on the clock. */
        suspend fun cycle(poller: KeepConnectedPoller, wait: Boolean = true): KeepConnectedCycle = poller.pollOnce().also {
            if (it is KeepConnectedCycle.Reconnecting) { reasons += poller.lastFailureReason; delays += it.delayMillis; if (wait) skipped += it.delayMillis }
        }

        /** No try waited out Hermes' hold, or a silent connection: that takes [ANSWER_MILLIS], and half of it is ample on a loaded PC. */
        fun assertPrompt(what: String, millis: Long) {
            assertTrue("$what only after Hermes' hold", waits.all { it == 0 })
            assertTrue("$what only after $millis ms", millis < ANSWER_MILLIS / 2)
        }

        override fun close() { clients.forEach { it.closeNative() }; proxy.close(); server.shutdown() }
    }

    private suspend fun <T> timed(block: suspend () -> T): Pair<T, Long> {
        val start = System.nanoTime()
        return block() to (System.nanoTime() - start) / 1_000_000
    }

    @Test fun keepConnectedRecoversWithinSecondsOfTheLinkReturning() = runBlocking<Unit> {
        Rig(dropConnections = true).use { rig ->
            val poller = rig.poller()
            val (started, startMs) = timed { rig.cycle(poller) }
            assertEquals(KeepConnectedCycle.Connected, started)
            rig.assertPrompt("a start connected", startMs)

            rig.linkDown()
            repeat(2) { assertTrue(rig.cycle(poller) is KeepConnectedCycle.Reconnecting) }
            var back = 0L
            // The link returns while the next try waits on a connection opened during the outage.
            rig.awaitAnswers()
            val recovered = coroutineScope {
                launch { delay(400); back = System.nanoTime(); rig.proxy.up = true }
                rig.cycle(poller)
            }
            val recoveredAfter = (System.nanoTime() - back) / 1_000_000
            println("KEEP_E_REPRO drop=true recoveredAfterMs=$recoveredAfter connections=${rig.proxy.accepted.get()} reasons=${rig.reasons.distinct()}")
            assertEquals(KeepConnectedCycle.Connected, recovered)
            rig.assertPrompt("recovered", recoveredAfter)
            assertTrue("each try after the stall used a fresh connection", rig.proxy.accepted.get() > 2)
            // The phone could open connections; they went silent. The owner is told the connection was lost, not that Hermes failed.
            assertEquals(listOf("Lost the connection to Hermes"), rig.reasons.distinct())
        }
    }

    @Test fun afterALongOutageTheNextTryOrANetworkChangeConnectsAtOnce() = runBlocking<Unit> {
        Rig(dropConnections = true).use { rig ->
            val poller = rig.poller()
            assertEquals(KeepConnectedCycle.Connected, rig.cycle(poller))
            rig.linkDown()
            repeat(7) { assertTrue(rig.cycle(poller) is KeepConnectedCycle.Reconnecting) }
            // 473: this proxy takes the connection and then holds it, so the tries reached Hermes and their waits stay under a minute.
            // 191's fifteen minutes are for a try that never got there, covered by aLongOutageSettlesAtSixTriesAnHourThenFour.
            assertTrue("a held answer waits under a minute: ${rig.delays}", rig.delays.last() in 30_000L..60_000L)

            rig.awaitAnswers()
            rig.proxy.up = true
            // Android reports a network change: the service restarts with a new client and poller, whose first try does not wait.
            val (restarted, restartMs) = timed { rig.cycle(rig.poller()) }
            // Or no callback comes (a VPN hides the change): the old poller's next try, a minute later, connects as it runs.
            val (nextTry, nextTryMs) = timed { rig.cycle(poller) }
            println("KEEP_E_LONG_OUTAGE delays=${rig.delays} restartMs=$restartMs nextTryMs=$nextTryMs connections=${rig.proxy.accepted.get()}")
            assertEquals(KeepConnectedCycle.Connected, restarted)
            rig.assertPrompt("a restart connected", restartMs)
            assertEquals(KeepConnectedCycle.Connected, nextTry)
            rig.assertPrompt("the next try connected", nextTryMs)
        }
    }

    @Test fun withoutDroppingTheSilentConnectionTheSamePollerNeverRecovers() = runBlocking<Unit> {
        // Negative control: the identical scenario and poller, minus the drop. Every retry goes into the dead connection.
        Rig(dropConnections = false).use { rig ->
            val poller = rig.poller()
            assertEquals(KeepConnectedCycle.Connected, rig.cycle(poller))
            rig.linkDown()
            repeat(2) { assertTrue(rig.cycle(poller) is KeepConnectedCycle.Reconnecting) }
            rig.proxy.up = true
            val served = rig.server.requestCount
            repeat(3) { assertTrue("never connected again", rig.cycle(poller) is KeepConnectedCycle.Reconnecting) }
            println("KEEP_E_REPRO drop=false recoveredAfterMs=-1 connections=${rig.proxy.accepted.get()} reasons=${rig.reasons.distinct()}")
            assertEquals("no fresh connection was ever opened", 1, rig.proxy.accepted.get())
            assertEquals("no try reached Hermes after the link came back", served, rig.server.requestCount)
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun aStartAndALostLinkBothConnectOnTheFirstAnswer() = runTest {
        var now = 0L
        var fail = false
        val calls = mutableListOf<String>()
        val poller = KeepConnectedPoller(
            origin = origin, owner = "owner", cursors = cursors(), profiles = { profiles }, signedInProfile = { "default" },
            nowMillis = { now },
            poll = { _, after ->
                calls += "poll"
                if (fail) { fail = false; throw SocketTimeoutException("timeout") }
                delay(25_000)
                KeepConnectedPage(emptyList(), after)
            },
            onEvent = { _, _ -> },
            probe = { _, after -> calls += "probe"; KeepConnectedPage(emptyList(), after) },
        )
        var before = testScheduler.currentTime
        assertEquals("a start, or a restart after a network change, asks without waiting", KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(0L, testScheduler.currentTime - before)
        fail = true
        assertTrue(poller.pollOnce() is KeepConnectedCycle.Reconnecting)
        assertEquals("Lost the connection to Hermes", poller.lastFailureReason)
        now = 60_000
        before = testScheduler.currentTime
        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals("the answer did not wait out Hermes' 25 s hold", 0L, testScheduler.currentTime - before)
        assertEquals("", poller.lastFailureReason)
        assertEquals(listOf("probe", "poll", "probe"), calls)
        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals("then it long-polls again", "poll", calls.last())
    }

    @Test fun aTryThatTimedOutGoesAgainAtOnceAndALostAnswerWaitsUnderAMinute() = runBlocking<Unit> {
        var now = 0L
        var slow = true
        val poller = KeepConnectedPoller(
            origin = origin, owner = "owner", cursors = cursors(), profiles = { profiles }, signedInProfile = { "default" },
            nowMillis = { now },
            poll = { _, _ -> if (slow) now += 35_000; throw SocketTimeoutException("timeout") },
            onEvent = { _, _ -> },
        )
        assertEquals("a 35 s timeout is not followed by another wait", KeepConnectedCycle.Reconnecting(1L), poller.pollOnce())
        slow = false
        // 473: a bare "timeout" is a try Hermes took and did not answer, so the minutes never apply and every wait stays under 60 s.
        val delays = (2..8).map { (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis.also { now += it } }
        assertEquals(listOf(2_000L, 4_000L, 8_000L, 16_000L, 60_000L, 60_000L, 60_000L), delays)
        assertEquals(900_000L, keepConnectedLinkRetryAt(startedAtMillis = 0, completedAtMillis = 36_000, failures = 7))
        assertEquals(900_000L, keepConnectedLinkRetryAt(startedAtMillis = 0, completedAtMillis = 75_000, failures = 7))
        assertEquals(900_100L, keepConnectedLinkRetryAt(startedAtMillis = 100, completedAtMillis = 200, failures = 7))
        assertEquals(60_000L, keepConnectedBackoffMs(7, longWait = false))
        assertEquals(60_000L, keepConnectedLinkRetryAt(startedAtMillis = 0, completedAtMillis = 0, failures = 9, longWait = false))
        assertFalse(keepConnectedLinkFailure(ApiFailure(503, "", true)))
        assertFalse(keepConnectedLinkFailure(KeepConnectedPageException()))
        assertTrue(keepConnectedLinkFailure(SocketTimeoutException("timeout")))
        assertTrue(keepConnectedLinkFailure(ConnectException("refused")))
    }

    @Test fun aLongOutageSettlesAtSixTriesAnHourThenFour() = runBlocking<Unit> {
        // Hermes' computer asleep all night: every try waits out the 15 s connect timeout and fails.
        var now = 0L
        val starts = mutableListOf<Long>()
        val poller = KeepConnectedPoller(
            origin = origin, owner = "owner", cursors = cursors(), profiles = { profiles }, signedInProfile = { "default" },
            nowMillis = { now },
            poll = { _, _ -> starts += now; now += 15_000; throw SocketTimeoutException("connect timed out") },
            onEvent = { _, _ -> },
        )
        while (now < 7_200_000L) {
            val cycle = poller.pollOnce()
            if (cycle is KeepConnectedCycle.Reconnecting) now += cycle.delayMillis
        }
        val firstHour = starts.count { it < 3_600_000L }
        val secondHour = starts.count { it in 3_600_000L until 7_200_000L }
        println("KEEP_E_OUTAGE triesFirstHour=$firstHour triesSecondHour=$secondHour")
        // 191: the first five tries go back to back, then each waits five minutes and after that fifteen, so an all-night outage costs
        // about ten tries in its first hour and four in each one after, where it used to cost sixty.
        assertTrue("first hour: $firstHour tries", firstHour in 5..12)
        assertTrue("then an hour: $secondHour tries", secondHour in 3..5)
        assertTrue("after the first five, five minutes apart at least", starts.zipWithNext { a, b -> b - a }.drop(5).all { it >= 295_000L })
        assertEquals("Can't reach Hermes. Retrying…", keepConnectedReasonText(poller.lastFailureReason))
    }

    @Test fun onlyALostLinkDropsTheConnections() = runBlocking<Unit> {
        var now = 0L
        var drops = 0
        var failure: Exception = SocketTimeoutException("timeout")
        val poller = KeepConnectedPoller(
            origin = origin, owner = "owner", cursors = cursors(), profiles = { profiles }, signedInProfile = { "default" },
            nowMillis = { now },
            poll = { _, _ -> throw failure },
            onEvent = { _, _ -> },
            onLinkFailure = { drops++ },
        )
        poller.pollOnce()
        assertEquals(1, drops)
        failure = ApiFailure(503, "", true)
        now += 120_000
        poller.pollOnce()
        assertEquals("an answer from Hermes, even an error, proves the connection works", 1, drops)
    }

    @Test fun aSignWhileReconnectingBringsOneFreshTryAtOnce() = runBlocking<Unit> {
        Rig(dropConnections = true).use { rig ->
            val poller = rig.poller()
            assertEquals(KeepConnectedCycle.Connected, rig.cycle(poller))
            rig.linkDown()
            repeat(6) { assertTrue(rig.cycle(poller) is KeepConnectedCycle.Reconnecting) }
            // The seventh failure leaves the fifteen-minute wait in place: the clock is not moved past it (191).
            assertTrue(rig.cycle(poller, wait = false) is KeepConnectedCycle.Reconnecting)
            // 473: the proxy holds this connection too, so the wait in place before the sign is the minute cap, not fifteen minutes.
            assertTrue("a held answer waits under a minute: ${rig.delays.last()}", rig.delays.last() in 30_000L..60_000L)

            // The first of the seven tries rode the connection the link took down; each of the others opened its own.
            withTimeout(ANSWER_MILLIS) { while (rig.proxy.accepted.get() < 7) delay(10) }
            rig.proxy.dropHeld()
            rig.awaitAnswers()
            rig.proxy.up = true
            val served = rig.server.requestCount
            assertTrue("without a sign nothing is tried before the fifteen minutes are up", rig.cycle(poller, wait = false) is KeepConnectedCycle.Reconnecting)
            assertEquals(served, rig.server.requestCount)

            val connections = rig.proxy.accepted.get()
            rig.nudge(poller)
            val (nudged, nudgedMs) = timed { rig.cycle(poller) }
            println("KEEP_E_NUDGE nudgedMs=$nudgedMs newConnections=${rig.proxy.accepted.get() - connections} tries=${rig.server.requestCount - served}")
            assertEquals(KeepConnectedCycle.Connected, nudged)
            rig.assertPrompt("the nudged try connected", nudgedMs)
            assertEquals("one try", 1, rig.server.requestCount - served)
            assertEquals("on a fresh connection", connections + 1, rig.proxy.accepted.get())
        }
    }

    @Test fun aNudgedTryGetsOneBoundedEarlyFollowUpThenReturnsToTheLongWait() = runBlocking<Unit> {
        var now = 0L
        var tries = 0
        val poller = KeepConnectedPoller(
            origin = origin, owner = "owner", cursors = cursors(), profiles = { profiles }, signedInProfile = { "default" },
            nowMillis = { now },
            poll = { _, _ -> tries++; now += 15_000; throw SocketTimeoutException("connect timed out") },
            onEvent = { _, _ -> },
        )
        repeat(7) { (poller.pollOnce() as? KeepConnectedCycle.Reconnecting)?.let { now += it.delayMillis } }
        // The eighth try fails and its minute's wait has not run out 10 s later.
        assertTrue(poller.pollOnce() is KeepConnectedCycle.Reconnecting)
        val before = tries
        now += 10_000
        assertTrue("not due yet", poller.pollOnce() is KeepConnectedCycle.Reconnecting)
        assertEquals(before, tries)
        poller.retryNow()
        val after = poller.pollOnce() as KeepConnectedCycle.Reconnecting
        assertEquals("exactly one try", before + 1, tries)
        assertTrue("the failed nudged try is followed promptly: ${after.delayMillis}", after.delayMillis <= 16_000L)
        now += after.delayMillis
        val followUp = poller.pollOnce() as KeepConnectedCycle.Reconnecting
        assertEquals("the follow-up happens without another nudge", before + 2, tries)
        assertTrue("only one follow-up is allowed before the long wait returns: ${followUp.delayMillis}", followUp.delayMillis >= 240_000L)
    }

    @Test fun flappingSignalsStillStayBehindTheNudgeDebounceAfterALongOutage() = runTest {
        var now = 0L
        var tries = 0
        val nudge = KeepConnectedNudge({ now })
        val poller = KeepConnectedPoller(
            origin = origin, owner = "owner", cursors = cursors(), profiles = { profiles }, signedInProfile = { "default" },
            nowMillis = { now },
            poll = { _, _ -> tries++; throw SocketTimeoutException("connect timed out") },
            onEvent = { _, _ -> },
        )
        repeat(7) { now += (poller.pollOnce() as KeepConnectedCycle.Reconnecting).delayMillis }
        assertTrue(poller.pollOnce() is KeepConnectedCycle.Reconnecting) // the eighth failure starts a fifteen-minute wait
        assertEquals(8, tries)

        assertEquals("the first sign may try at once", 0L, nudge.waitMillis(KeepConnectedService.STATUS_RECONNECTING))
        poller.retryNow()
        val firstNudged = poller.pollOnce() as KeepConnectedCycle.Reconnecting
        assertEquals(9, tries)
        assertTrue("the nudged retry does not go straight back to fifteen minutes", firstNudged.delayMillis <= 30_000L)

        // 473: a sign inside the 30 s window waits out the rest of it, so the owner's unlock is delayed, never dropped.
        now += 1_000
        assertEquals(KEEP_CONNECTED_NUDGE_DEBOUNCE_MILLIS - 1_000, nudge.waitMillis(KeepConnectedService.STATUS_RECONNECTING))

        // One sign per second for two minutes: a sign inside the window is delayed by the rest of it, never dropped, so only the
        // signs that fall on an expired window bring a try and each of those leaves a bounded wait behind.
        var honoured = 0
        repeat(120) {
            now += 1_000
            val wait = nudge.waitMillis(KeepConnectedService.STATUS_RECONNECTING)
            assertTrue("a sign waits inside the window, got $wait", wait in 0 until KEEP_CONNECTED_NUDGE_DEBOUNCE_MILLIS)
            if (wait != 0L) return@repeat
            honoured++
            poller.retryNow()
            val retry = poller.pollOnce() as KeepConnectedCycle.Reconnecting
            assertTrue("each nudged try stays bounded: ${retry.delayMillis}", retry.delayMillis <= 16_000L)
        }
        println("KEEP_E_NUDGE_FLAP honouredIn120s=$honoured")
        assertTrue("a flapping network gets at most one nudged try per thirty seconds: $honoured", honoured in 3..5)
    }

    @Test fun aNudgeWaitsOutTheDebounceOnlyWhileReconnecting() {
        var now = 0L
        val nudge = KeepConnectedNudge({ now })
        for (status in listOf(KeepConnectedService.STATUS_OFF, KeepConnectedService.STATUS_STARTING,
                KeepConnectedService.STATUS_CONNECTED, KeepConnectedService.STATUS_SIGNED_OUT)) {
            assertEquals("$status takes no early try", 0L, nudge.waitMillis(status))
        }
        assertEquals("the first sign while reconnecting tries at once and records it", 0L, nudge.waitMillis(KeepConnectedService.STATUS_RECONNECTING))
        now = 29_999
        assertEquals("a sign inside the 30 s window waits the rest of it", 1L, nudge.waitMillis(KeepConnectedService.STATUS_RECONNECTING))
        now = 30_000
        assertEquals(0L, nudge.waitMillis(KeepConnectedService.STATUS_RECONNECTING))
        // A network that comes and goes every second for an hour while reconnecting never waits longer than the window.
        for (second in 1..3_600) {
            now = 30_000L + second * 1_000L
            val wait = nudge.waitMillis(KeepConnectedService.STATUS_RECONNECTING)
            assertTrue("second $second waited $wait", wait in 0 until KEEP_CONNECTED_NUDGE_DEBOUNCE_MILLIS)
        }
    }

    /**
     * K2 (22 Nov 2026): the owner's phone stopped polling and sat on a reason-less Retrying line. Every timeout inside a try runs on a clock
     * that stops while Android pauses Beacon; a try timed on the clock that keeps counting now says so when it returns, without a
     * permanent wake lock and its 30 s tick.
     */
    @Test fun aTryThatOutlivedItsTimeoutSaysAndroidPausedBeacon() {
        val budget = keepConnectedHoldTimeoutMillis(KEEP_CONNECTED_LONG_POLL_SECONDS)
        assertFalse("a try that ended inside its own timeout", keepConnectedPauseDetected(budget, budget))
        assertFalse("the pause grace itself is not a pause", keepConnectedPauseDetected(budget + KEEP_CONNECTED_PAUSE_GRACE_MILLIS, budget))
        assertTrue("past the timeout and the grace, Android froze the process",
            keepConnectedPauseDetected(budget + KEEP_CONNECTED_PAUSE_GRACE_MILLIS + 1, budget))
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun aConnectedCycleClearsTheLostLinkSoTheProfileListIsReadAgain() = runTest {
        var now = 0L
        var drops = 0
        var primaryFails = false
        val linkDownSeen = mutableListOf<Boolean>()
        val poller = KeepConnectedPoller(
            origin = origin, owner = "owner",
            cursors = cursors().apply { reset(origin, "owner", "work", 0) },
            profiles = { linkDown -> linkDownSeen += linkDown; listOf("default", "work") },
            signedInProfile = { "default" },
            nowMillis = { now },
            poll = { profile, after ->
                if (profile == "work" || primaryFails) throw SocketTimeoutException("timeout")
                KeepConnectedPage(emptyList(), after)
            },
            onEvent = { _, _ -> },
            onLinkFailure = { drops++ },
        )
        // The signed-in profile answers while another one's poll times out: Connected, and the silent connection is still dropped.
        assertEquals(KeepConnectedCycle.Connected, poller.pollOnce())
        assertEquals(1, drops)
        now += 120_000
        poller.pollOnce()
        assertEquals("a Connected cycle leaves the profile list free to be read", listOf(false, false), linkDownSeen)
        // The signed-in profile loses the link too: now the list is not read while the link is down.
        primaryFails = true
        now += 120_000
        assertTrue(poller.pollOnce() is KeepConnectedCycle.Reconnecting)
        now += 120_000
        poller.pollOnce()
        assertEquals(listOf(false, false, false, true), linkDownSeen)
    }
}
