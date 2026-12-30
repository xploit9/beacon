package dev.hermes.android.ui.terminal

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class HostTerminalControllerTest {
    private val id1 = "A".repeat(43)
    private val id2 = "B".repeat(43)
    private val ticket1 = "T".repeat(43)
    private val ticket2 = "U".repeat(43)
    private val ticket3 = "V".repeat(43)

    private fun meta(id: String, reconnected: Boolean = false, truncated: Boolean = false, retention: Int = 900) =
        HERMES_TERMINAL_META_PREFIX + """{"shell":"pwsh","terminalId":"$id","cwd":"C:\\work","reconnected":$reconnected,"retentionSeconds":$retention,"truncated":$truncated}"""

    private fun TestScope.open(controller: HostTerminalController, transport: FakeTransport, sink: HostTerminalSink, id: String = id1, meta: String = meta(id)): FakeSocket {
        controller.unlock()
        controller.prepare(sink, "work", 80, 24)
        runCurrent()
        val socket = transport.dials.last()
        socket.meta(meta)
        runCurrent()
        return socket
    }

    @Test fun anUnopenedSocketIsCancelledTenSecondsFromDialEvenAfterLeaving() = runTest {
        for (leave in listOf(true, false)) {
            val wire = FakeTransport(HostTerminalTicket.Ready(ticket1))
            val shell = HostTerminalController(wire, backgroundScope)
            shell.unlock()
            shell.prepare(FakeSink(), "work", 80, 24)
            runCurrent()
            advanceTimeBy(8_000)
            if (leave) shell.detach()
            advanceTimeBy(1_999)
            assertFalse(wire.dials.single().closed)
            advanceTimeBy(1)
            runCurrent()
            assertTrue(wire.dials.single().cancelled)
            assertEquals(if (leave) null else HostTerminalOutcome.Disconnected, shell.state.value.outcome)
        }
    }

    @Test fun aTranscriptDoesNotHideTheConnectingLabel() {
        val page = java.io.File("src/main/java/dev/hermes/android/ui/terminal/HostTerminalPage.kt").readText()
        assertTrue(page.contains("else if (state.phase != HostTerminalPhase.Open) {"))
        val status = page.substringAfter("Text(uiText(\"Connecting...\")").substringBefore("color = Color.White")
        assertTrue(status.contains("Alignment.TopCenter") && status.contains("liveRegion = LiveRegionMode.Polite"))
    }

    @Test fun prepareBeforeUnlockDialsNothing() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1))
        val controller = HostTerminalController(transport, backgroundScope)
        val sink = FakeSink()
        assertEquals(HostTerminalPhase.Locked, controller.state.value.phase)
        controller.prepare(sink, "work", 80, 24)
        runCurrent()
        assertEquals(0, transport.dials.size)
        controller.unlock()
        controller.prepare(sink, "work", 80, 24)
        runCurrent()
        assertEquals(1, transport.dials.size)
    }

    @Test fun openingDialsWithOwnTicketAndStreamsOutputOnlyWhileOpen() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1))
        val sink = FakeSink()
        val controller = HostTerminalController(transport, backgroundScope)
        val socket = open(controller, transport, sink)
        assertEquals(ticket1, socket.query["ticket"])
        assertEquals("80", socket.query["cols"])
        assertEquals("24", socket.query["rows"])
        assertEquals("work", socket.query["profile"])
        assertFalse(socket.query.containsKey("attach"))
        assertEquals(HostTerminalPhase.Open, controller.state.value.phase)
        assertEquals(id1, controller.state.value.terminalId)
        assertEquals(listOf("reset:false"), sink.events)
        socket.binary("whoami\r\n")
        runCurrent()
        assertEquals(listOf("reset:false", "write:whoami\r\n"), sink.events)
        assertTrue(controller.sendInput("dir\r"))
        assertEquals("dir\r", socket.sent.single())
        socket.binary("output")
        runCurrent()
        assertEquals("write:output", sink.events.last())
    }

    @Test fun invalidOrMismatchedMetadataFailsClosedWithoutRendering() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1))
        val sink = FakeSink()
        val controller = HostTerminalController(transport, backgroundScope)
        controller.unlock()
        controller.prepare(sink, "work", 80, 24)
        runCurrent()
        val socket = transport.dials.single()
        socket.meta(HERMES_TERMINAL_META_PREFIX + """{"shell":"pwsh","terminalId":"short"}""")
        runCurrent()
        assertEquals(HostTerminalPhase.Finished, controller.state.value.phase)
        assertEquals(HostTerminalOutcome.Unavailable, controller.state.value.outcome)
        assertNull(controller.state.value.terminalId)
        assertTrue(socket.closed)
        assertTrue(sink.events.isEmpty())

        val second = FakeTransport(HostTerminalTicket.Ready(ticket2), HostTerminalTicket.Ready(ticket3))
        val resumeSink = FakeSink()
        val resumed = HostTerminalController(second, backgroundScope)
        open(resumed, second, FakeSink())
        resumed.detach()
        resumed.unlock()
        resumed.prepare(resumeSink, "work", 80, 24)
        runCurrent()
        val resumedSocket = second.dials.last()
        assertEquals(id1, resumedSocket.query["attach"])
        resumedSocket.meta(meta(id2, reconnected = true))
        runCurrent()
        assertEquals(HostTerminalPhase.Finished, resumed.state.value.phase)
        assertEquals(HostTerminalOutcome.Unavailable, resumed.state.value.outcome)
        assertEquals("Refused metadata cannot replace the original shell", id1, resumed.state.value.terminalId)
        assertTrue(resumedSocket.closed)
        assertTrue(resumeSink.events.isEmpty())
    }

    @Test fun reattachAfterDetachUsesFreshTicketAndResumeFrames() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1), HostTerminalTicket.Ready(ticket2))
        val sink1 = FakeSink()
        val controller = HostTerminalController(transport, backgroundScope)
        val first = open(controller, transport, sink1)
        first.binary("old")
        runCurrent()
        controller.detach()
        assertEquals(HostTerminalPhase.Locked, controller.state.value.phase)
        assertEquals(id1, controller.state.value.terminalId)
        assertTrue(first.closed)
        assertEquals("Detach keeps the server shell for reattach", 1, transport.dials.size)

        val sink2 = FakeSink()
        controller.unlock()
        controller.prepare(sink2, "work", 100, 30)
        runCurrent()
        val second = transport.dials.last()
        assertEquals(ticket2, second.query["ticket"])
        assertNotEquals(ticket1, second.query["ticket"])
        assertEquals(id1, second.query["attach"])
        assertEquals("100", second.query["cols"])
        assertEquals("30", second.query["rows"])
        assertEquals("work", second.query["profile"])
        second.meta(meta(id1, reconnected = true, truncated = true))
        runCurrent()
        assertEquals(HostTerminalPhase.Open, controller.state.value.phase)
        assertEquals(listOf("\u001b[RESIZE:100;29]", "\u001b[RESIZE:100;30]"), second.sent)
        assertEquals(listOf("reset:true"), sink2.events)
        second.binary("replay")
        runCurrent()
        assertEquals(listOf("reset:true", "write:replay"), sink2.events)
    }

    @Test fun outputAndHermesRetentionNeverEndAnIdleShell() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1))
        val controller = HostTerminalController(transport, backgroundScope)
        val socket = open(controller, transport, FakeSink(), meta = meta(id1, retention = 60))
        advanceTimeBy(899_999)
        socket.binary("build output")
        runCurrent()
        advanceTimeBy(1)
        controller.detach()
        runCurrent()
        assertTrue(socket.closed)
        assertEquals(id1, controller.state.value.terminalId)
        assertEquals(1, transport.dials.size)
    }

    @Test fun detachedTerminalIdReattachesOnANewController() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1), HostTerminalTicket.Ready(ticket2))
        val first = HostTerminalController(transport, backgroundScope)
        open(first, transport, FakeSink())
        first.detach()
        val retained = first.state.value.terminalId
        assertEquals(id1, retained)

        val second = HostTerminalController(transport, backgroundScope, retained)
        val sink = FakeSink()
        second.unlock()
        second.prepare(sink, "work", 80, 24)
        runCurrent()
        val resumed = transport.dials.last()
        assertEquals(id1, resumed.query["attach"])
        resumed.meta(meta(id1, reconnected = true))
        runCurrent()
        assertEquals(HostTerminalPhase.Open, second.state.value.phase)
        assertEquals(listOf("reset:true"), sink.events)
    }

    @Test fun explicitCloseEndsTheShellImmediatelyAndKeepsNoContent() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1), HostTerminalTicket.Ready(ticket2))
        val sink = FakeSink()
        val controller = HostTerminalController(transport, backgroundScope)
        val socket = open(controller, transport, sink)
        socket.binary("secret output")
        runCurrent()
        controller.close()
        assertEquals(HostTerminalPhase.Finished, controller.state.value.phase)
        assertEquals(HostTerminalOutcome.Closed, controller.state.value.outcome)
        assertNull(controller.state.value.terminalId)
        assertTrue(socket.closed)
        runCurrent()
        val closeDial = transport.dials.last()
        assertEquals("close", closeDial.query["action"])
        assertEquals(id1, closeDial.query["attach"])
        assertEquals(ticket2, closeDial.query["ticket"])
    }

    @Test fun closingDuringStartupUsesTheLateIdWithoutRenderingAndTimesOut() = runTest {
        for (late in listOf(false, true)) {
            val wire = FakeTransport(HostTerminalTicket.Ready(ticket1))
            val shell = HostTerminalController(wire, backgroundScope)
            val sink = FakeSink()
            shell.unlock()
            shell.prepare(sink, "work", 80, 24)
            runCurrent()
            val ids = mutableListOf<String>()
            backgroundScope.launch { shell.removeTab()?.let { ids += it } }
            runCurrent()
            if (late) advanceTimeBy(10_001)
            wire.dials.single().meta(meta(id1))
            runCurrent()
            assertEquals(if (late) emptyList() else listOf(id1), ids)
            assertTrue(sink.events.isEmpty())
            assertTrue(wire.dials.single().closed)
        }
    }

    @Test fun closeAndFailureCodesClearOrRetainTheShellIdAsRequired() = runTest {
        data class Case(val code: Int, val reason: String, val outcome: HostTerminalOutcome, val retained: Boolean)
        val cases = listOf(
            Case(4401, "Signed out", HostTerminalOutcome.SignedOut, true),
            Case(4410, "Process exited", HostTerminalOutcome.Ended, false),
            Case(4403, "denied", HostTerminalOutcome.Unavailable, true),
            Case(4409, "superseded", HostTerminalOutcome.TakenOver, true),
            Case(1013, "capacity", HostTerminalOutcome.Capacity, true),
            Case(1001, "stalled", HostTerminalOutcome.Disconnected, true),
        )
        for (case in cases) {
            val transport = FakeTransport(HostTerminalTicket.Ready(ticket1))
            val sink = FakeSink()
            val controller = HostTerminalController(transport, backgroundScope)
            val socket = open(controller, transport, sink)
            socket.closing(case.code, case.reason)
            runCurrent()
            assertEquals("code ${case.code}", HostTerminalPhase.Finished, controller.state.value.phase)
            assertEquals("code ${case.code}", case.outcome, controller.state.value.outcome)
            assertEquals("code ${case.code} retain", if (case.retained) id1 else null, controller.state.value.terminalId)
            assertTrue(socket.closed)
        }
        val failedTransport = FakeTransport(HostTerminalTicket.Ready(ticket1))
        val failedController = HostTerminalController(failedTransport, backgroundScope)
        val failedSink = FakeSink()
        val failedSocket = open(failedController, failedTransport, failedSink)
        failedSocket.failure(null)
        runCurrent()
        assertEquals(HostTerminalOutcome.Disconnected, failedController.state.value.outcome)
        assertEquals("A dropped connection may reattach", id1, failedController.state.value.terminalId)

        val deniedTransport = FakeTransport(HostTerminalTicket.Ready(ticket1))
        val deniedController = HostTerminalController(deniedTransport, backgroundScope)
        val deniedSocket = open(deniedController, deniedTransport, FakeSink())
        deniedSocket.failure(404)
        runCurrent()
        assertEquals(HostTerminalOutcome.Unavailable, deniedController.state.value.outcome)
        assertEquals(id1, deniedController.state.value.terminalId)
    }

    @Test fun takeoverRequiresManualRetryAndEveryRefusalKeepsTheOriginalId() = runTest {
        val wire = FakeTransport(HostTerminalTicket.Ready(ticket1), HostTerminalTicket.Unavailable(false),
            HostTerminalTicket.Unsupported, HostTerminalTicket.Ready(ticket2))
        val shell = HostTerminalController(wire, backgroundScope)
        open(shell, wire, FakeSink()).closing(4409)
        runCurrent()
        assertEquals(HostTerminalOutcome.TakenOver, shell.state.value.outcome)
        assertEquals(1, wire.dials.size)
        repeat(3) {
            shell.retry(FakeSink())
            runCurrent()
            assertEquals(id1, wire.ticketQueries.last()["attach"])
            assertEquals(id1, shell.state.value.terminalId)
        }
        assertEquals(id1, wire.dials.last().query["attach"])
    }

    @Test fun silentUpgradeKeepsItsHandleAndShortOpensExhaustTheRetryBudget() = runTest {
        val wire = FakeTransport(*Array(9) { HostTerminalTicket.Ready(ticket1) })
        val shell = HostTerminalController(wire, backgroundScope, id1)
        val sink = FakeSink()
        shell.unlock()
        shell.prepare(sink, "work", 80, 24)
        runCurrent()
        advanceTimeBy(9_999)
        assertFalse(wire.dials.single().closed)
        advanceTimeBy(1)
        runCurrent()
        assertTrue(wire.dials.single().closed)
        assertEquals(id1, shell.state.value.terminalId)
        repeat(5) {
            shell.retryLost(sink) { true }
            runCurrent()
            wire.dials.last().meta(meta(id1, reconnected = true))
            runCurrent()
            wire.dials.last().failure()
            runCurrent()
        }
        shell.retryLost(sink) { true }
        runCurrent()
        assertEquals(6, wire.dials.size)
    }

    @Test fun dashboardRestartAndNetworkLossKeepTheSameShellForRetry() = runTest {
        for (loss in listOf(1011, 1012, 1001, null)) {
            val transport = FakeTransport(HostTerminalTicket.Ready(ticket1), HostTerminalTicket.Ready(ticket2))
            val controller = HostTerminalController(transport, backgroundScope)
            val socket = open(controller, transport, FakeSink())
            if (loss == null) socket.failure() else socket.closing(loss)
            runCurrent()
            assertEquals(id1, controller.state.value.terminalId)
            controller.retry(FakeSink())
            runCurrent()
            assertEquals(id1, transport.dials.last().query["attach"])
            transport.dials.last().meta(meta(id1, reconnected = true))
            runCurrent()
            assertEquals(HostTerminalPhase.Open, controller.state.value.phase)
        }
    }

    @Test fun hermesRestartReplacesOnlyAGoneShellAndExitEndsTheTab() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1), HostTerminalTicket.Ready(ticket2))
        val controller = HostTerminalController(transport, backgroundScope, id1)
        val sink = FakeSink()
        controller.unlock()
        controller.prepare(sink, "work", 80, 24)
        runCurrent()
        transport.dials.single().closing(4410, "expired")
        runCurrent()
        assertNull(transport.dials.last().query["attach"])
        transport.dials.last().meta(meta(id2))
        transport.dials.last().binary("new prompt")
        runCurrent()
        assertEquals(id2, controller.state.value.terminalId)
        assertEquals(listOf("reset:false", "write:new prompt"), sink.events)
        transport.dials.last().closing(4410, "Process exited")
        runCurrent()
        assertEquals(HostTerminalOutcome.Ended, controller.state.value.outcome)
        assertEquals(2, transport.dials.size)
    }

    @Test fun retryAfterTransientFailureReattachesWithFreshTicket() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1), HostTerminalTicket.Ready(ticket2), HostTerminalTicket.Ready(ticket3))
        val controller = HostTerminalController(transport, backgroundScope)
        open(controller, transport, FakeSink())
        controller.detach()
        controller.unlock()
        controller.prepare(FakeSink(), "work", 80, 24)
        runCurrent()
        val resumed = transport.dials.last()
        resumed.failure(null)
        runCurrent()
        assertEquals(HostTerminalPhase.Finished, controller.state.value.phase)
        assertEquals(HostTerminalOutcome.Disconnected, controller.state.value.outcome)
        assertEquals(id1, controller.state.value.terminalId)
        controller.detach()
        assertEquals(HostTerminalPhase.Locked, controller.state.value.phase)
        assertEquals(id1, controller.state.value.terminalId)
        controller.unlock()
        controller.prepare(FakeSink(), "work", 80, 24)
        runCurrent()
        val retried = transport.dials.last()
        assertEquals(ticket3, retried.query["ticket"])
        assertEquals(id1, retried.query["attach"])
        retried.meta(meta(id1, reconnected = true))
        runCurrent()
        assertEquals(HostTerminalPhase.Open, controller.state.value.phase)

    }

    @Test fun ticketRefusalsEndWithoutDialing() = runTest {
        for ((result, outcome, retained) in listOf(
            Triple(HostTerminalTicket.SignedOut, HostTerminalOutcome.SignedOut, false),
            Triple(HostTerminalTicket.Unsupported, HostTerminalOutcome.Unsupported, false),
            Triple(HostTerminalTicket.WebAccessOn, HostTerminalOutcome.WebAccessOn, false),
            Triple(HostTerminalTicket.Unavailable(retryable = false), HostTerminalOutcome.Unavailable, false),
        )) {
            val transport = FakeTransport(result)
            val sink = FakeSink()
            val controller = HostTerminalController(transport, backgroundScope)
            controller.unlock()
            controller.prepare(sink, "work", 80, 24)
            runCurrent()
            assertEquals(0, transport.dials.size)
            assertEquals(HostTerminalPhase.Finished, controller.state.value.phase)
            assertEquals(outcome, controller.state.value.outcome)
            assertEquals(if (retained) id1 else null, controller.state.value.terminalId)
            assertTrue(sink.events.isEmpty())
        }
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1), HostTerminalTicket.Unavailable(retryable = true))
        val controller = HostTerminalController(transport, backgroundScope)
        open(controller, transport, FakeSink())
        controller.detach()
        controller.unlock()
        controller.prepare(FakeSink(), "work", 80, 24)
        runCurrent()
        assertEquals(HostTerminalPhase.Finished, controller.state.value.phase)
        assertEquals(HostTerminalOutcome.Disconnected, controller.state.value.outcome)
        assertEquals(id1, controller.state.value.terminalId)
        assertEquals(1, transport.dials.size)
        val webAccess = FakeTransport(HostTerminalTicket.Ready(ticket1), HostTerminalTicket.WebAccessOn)
        val webController = HostTerminalController(webAccess, backgroundScope)
        open(webController, webAccess, FakeSink())
        webController.detach()
        webController.unlock()
        webController.prepare(FakeSink(), "work", 80, 24)
        runCurrent()
        assertEquals(HostTerminalOutcome.WebAccessOn, webController.state.value.outcome)
        assertEquals("Web access keeps the shell for a later reattach", id1, webController.state.value.terminalId)
        assertEquals(1, webAccess.dials.size)
    }

    @Test fun resizeUpdatesTheNextDialAndSendsOnlyChangedDimensionsWhileOpen() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1))
        val controller = HostTerminalController(transport, backgroundScope)
        assertFalse(controller.resize(120, 40))
        val socket = open(controller, transport, FakeSink())
        assertEquals("120", socket.query["cols"])
        assertEquals("40", socket.query["rows"])
        assertFalse("Initial PTY already has the dial size", controller.resize(120, 40))
        assertTrue(controller.resize(130, 45))
        assertEquals("\u001b[RESIZE:130;45]", socket.sent.single())
        assertTrue(controller.resize(9999, 9999))
        assertEquals(listOf("\u001b[RESIZE:130;45]", "\u001b[RESIZE:2000;1000]"), socket.sent)
        assertFalse(controller.resize(2000, 1000))
    }

    @Test fun sendingAndKeysDoNothingUntilOpenAndKeysUseHermesSequences() = runTest {
        val transport = FakeTransport(HostTerminalTicket.Ready(ticket1))
        val controller = HostTerminalController(transport, backgroundScope)
        controller.unlock()
        assertFalse(controller.sendInput("typing before the shell opens"))
        assertFalse(controller.sendKey(HostTerminalKey.Esc))
        controller.prepare(FakeSink(), "work", 80, 24)
        runCurrent()
        assertFalse(controller.sendKey(HostTerminalKey.Esc))
        val socket = transport.dials.single()
        socket.meta(meta(id1))
        runCurrent()
        assertTrue(controller.sendKey(HostTerminalKey.Esc))
        assertTrue(controller.sendKey(HostTerminalKey.Tab))
        assertTrue(controller.sendKey(HostTerminalKey.Up))
        assertTrue(controller.sendKey(HostTerminalKey.Down))
        assertTrue(controller.sendKey(HostTerminalKey.Right))
        assertTrue(controller.sendKey(HostTerminalKey.Left))
        assertEquals(listOf("\u001b", "\t", "\u001b[A", "\u001b[B", "\u001b[C", "\u001b[D"), socket.sent)
        assertFalse(controller.sendKey(HostTerminalKey.Copy))
        assertFalse(controller.sendKey(HostTerminalKey.Paste))
        assertEquals("Nothing was sent for non-shell keys", 6, socket.sent.size)
    }
}

private class FakeSocket(val query: Map<String, String>, private val listener: HostTerminalListener) : HostTerminalSocket {
    val sent = mutableListOf<String>()
    var closed = false
    var cancelled = false
    override fun send(bytes: ByteArray) = true
    override fun send(text: String): Boolean {
        if (closed || cancelled) return false
        sent += text
        return true
    }
    override fun close() { closed = true }
    override fun cancel() { cancelled = true; closed = true }
    fun meta(text: String) = listener.onText(text)
    fun binary(text: String) = listener.onBinary(text.toByteArray(Charsets.UTF_8))
    fun closing(code: Int, reason: String = "") = listener.onClosing(code, reason)
    fun failure(httpCode: Int? = null) = listener.onFailure(httpCode)
}

private class FakeTransport(private vararg val results: HostTerminalTicket) : HostTerminalTransport {
    private val queue = ArrayDeque(results.toList())
    val dials = mutableListOf<FakeSocket>()
    val ticketQueries = mutableListOf<Map<String, String>>()
    override suspend fun ticket(query: Map<String, String>): HostTerminalTicket {
        ticketQueries += query
        return queue.removeFirstOrNull() ?: HostTerminalTicket.Unavailable(retryable = false)
    }
    override fun dial(query: Map<String, String>, listener: HostTerminalListener): HostTerminalSocket {
        val socket = FakeSocket(query, listener)
        dials += socket
        if (query["action"] == "close") listener.onText(HERMES_TERMINAL_META_PREFIX + """{"terminalId":"${query["attach"]}","closed":true}""")
        return socket
    }
}

private class FakeSink : HostTerminalSink {
    val events = mutableListOf<String>()
    override fun reset(reconnected: Boolean) { events += "reset:$reconnected" }
    override fun write(bytes: ByteArray) { events += "write:" + String(bytes, Charsets.UTF_8) }
}
