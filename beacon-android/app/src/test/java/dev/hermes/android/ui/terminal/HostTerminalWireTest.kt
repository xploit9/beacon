package dev.hermes.android.ui.terminal

import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeBearerRecord
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class HostTerminalWireTest {
    private val terminalId = "A".repeat(43)
    private val ticket = "T".repeat(43)

    @Test fun ticketMintAndHostTerminalSocketFollowHermesOwnContract() = runBlocking<Unit> {
        val server = MockWebServer()
        val raw = LinkedBlockingQueue<okio.ByteString>()
        val received = LinkedBlockingQueue<String>()
        val serverSide = LinkedBlockingQueue<WebSocket>()
        server.enqueue(MockResponse().setHeader("Cache-Control", "no-store").setBody("""{"ticket":"$ticket","hermes_ticket":"hermes-1_x","path":"$HOST_TERMINAL_SOCKET_PATH","subprotocol":"$HOST_TERMINAL_PROTOCOL","profile":"work","expires_in":20}"""))
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(HERMES_TERMINAL_META_PREFIX + """{"shell":"pwsh","terminalId":"$terminalId","cwd":"C:\\work","reconnected":false,"retentionSeconds":900,"truncated":false}""")
                webSocket.send("hello from host\r\n".toByteArray(Charsets.UTF_8).toByteString())
                serverSide += webSocket
            }
            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) { raw += bytes }
            override fun onMessage(webSocket: WebSocket, text: String) { received += text }
        }))
        server.start()
        val client = clientFor(server)
        try {
            val transport = BeaconHostTerminalTransport(client)
            val ready = transport.ticket(hostTerminalDialQuery("work", 100, 30)) as HostTerminalTicket.Ready
            assertEquals(ticket, ready.ticket)
            val mint = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("POST", mint.method)
            assertEquals("/api/plugins/beacon/mobile/host-terminal/ticket", mint.requestUrl!!.encodedPath)
            assertEquals("work", mint.requestUrl!!.queryParameter("beacon_profile"))
            assertEquals("Bearer access-token", mint.getHeader("Authorization"))
            assertNull(mint.getHeader("X-Hermes-Session-Token"))
            val ticketRequest = JSONObject(mint.body.readUtf8())
            assertEquals(100, ticketRequest.getInt("cols"))
            assertEquals(30, ticketRequest.getInt("rows"))
            assertTrue(!ticketRequest.has("attach"))

            val texts = LinkedBlockingQueue<String>()
            val binaries = LinkedBlockingQueue<String>()
            val closing = LinkedBlockingQueue<String>()
            val socket = transport.dial(ready.dial(hostTerminalDialQuery("work", 100, 30)), object : HostTerminalListener {
                override fun onText(text: String) { texts += text }
                override fun onBinary(bytes: ByteArray) { binaries += String(bytes, Charsets.UTF_8) }
                override fun onClosing(code: Int, reason: String) { closing += "$code:$reason" }
                override fun onFailure(httpCode: Int?) { closing += "failed:$httpCode" }
            })
            val upgrade = server.takeRequest(5, TimeUnit.SECONDS)!!
            assertEquals("GET", upgrade.method)
            assertEquals("/api/plugins/beacon/host-terminal/ws", upgrade.requestUrl!!.encodedPath)
            assertEquals("$HOST_TERMINAL_PROTOCOL, $HOST_TERMINAL_TICKET_PREFIX$ticket", upgrade.getHeader("Sec-WebSocket-Protocol"))
            assertEquals("Only Hermes' own ticket rides in the address", "ticket=hermes-1_x", upgrade.requestUrl!!.encodedQuery)
            assertNull("The one-use tickets are the socket's only credentials", upgrade.getHeader("Authorization"))
            assertNull(upgrade.getHeader("X-Hermes-Session-Token"))
            assertNull("Hermes accepts a native client's absent Origin", upgrade.getHeader("Origin"))

            val start = parseHostTerminalStart(withTimeout(5_000) { texts.take() })
            assertNotNull(start)
            assertEquals(terminalId, start!!.terminalId)
            assertEquals("hello from host\r\n", withTimeout(5_000) { binaries.take() })
            assertTrue(socket.send("whoami\r"))
            assertEquals("whoami\r", withTimeout(5_000) { received.take() })
            assertTrue(socket.send(hostTerminalResizeFrame(120, 40)))
            assertEquals(hostTerminalResizeFrame(120, 40), withTimeout(5_000) { received.take() })

            val report = byteArrayOf(0, 127, -128, -1)
            assertTrue(socket.send(report))
            assertEquals(report.toByteString(), raw.poll(5, TimeUnit.SECONDS))
            val serverSocket = serverSide.take()
            serverSocket.send(HERMES_TERMINAL_META_PREFIX + """{"terminalId":"$terminalId","closed":true}""")
            serverSocket.close(1000, null)
            assertEquals(terminalId, parseHostTerminalClosed(withTimeout(5_000) { texts.take() })?.terminalId)
            assertEquals("1000:", withTimeout(5_000) { closing.take() })
            socket.close()
        } finally {
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun anOldHermesWithoutTheTicketRouteIsUnsupportedWithoutARetry() = runBlocking<Unit> {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"Webapp host-terminal tickets are unavailable on this surface"}"""))
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"detail":"Not Found"}"""))
        server.start()
        val client = clientFor(server)
        try {
            val transport = BeaconHostTerminalTransport(client)
            assertEquals(HostTerminalTicket.Unsupported, transport.ticket(hostTerminalDialQuery("work", 80, 24)))
            assertEquals(HostTerminalTicket.Unavailable(retryable = false), transport.ticket(hostTerminalDialQuery("work", 80, 24)))
            assertEquals("the 404 is not retried", 2, server.requestCount)
        } finally {
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun webAccessOnIsNotASignInAndANormal401StillSignsIn() = runBlocking<Unit> {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"web_access_on"}"""))
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"detail":"Verified native session required"}"""))
        server.start()
        val client = clientFor(server)
        try {
            val transport = BeaconHostTerminalTransport(client)
            assertEquals(HostTerminalTicket.WebAccessOn, transport.ticket(hostTerminalDialQuery("work", 80, 24)))
            assertEquals(HostTerminalTicket.SignedOut, transport.ticket(hostTerminalDialQuery("work", 80, 24)))
            assertEquals(2, server.requestCount)
        } finally {
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun signOutOnlyCarriesTheCapturedDeviceOnClose() = runBlocking<Unit> {
        val server = MockWebServer()
        repeat(2) { server.enqueue(MockResponse().setResponseCode(403)) }
        server.start()
        val client = clientFor(server)
        try {
            val wire = BeaconHostTerminalTransport(client, "captured-device")
            wire.ticket(hostTerminalDialQuery("work", 80, 24))
            assertNull(server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("X-Beacon-Device-ID"))
            wire.ticket(mapOf("attach" to terminalId, "action" to "close"))
            assertEquals("captured-device", server.takeRequest(5, TimeUnit.SECONDS)!!.getHeader("X-Beacon-Device-ID"))
        } finally {
            client.http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    private fun clientFor(server: MockWebServer): BeaconClient {
        val origin = "https://native.example"
        val bearer = NativeBearerRecord("access-token", "refresh-token", Long.MAX_VALUE, origin, "owner", "work", "portal")
        return BeaconClient(
            AuthContext(origin, emptyList(), "owner", "work", backend = "hermes-dashboard", bearer = bearer, nativeProvider = "portal"),
            null, persistContext = false,
        ) { builder ->
            builder.addInterceptor { chain ->
                val original = chain.request()
                chain.proceed(original.newBuilder().url(server.url(original.url.encodedPath).newBuilder().encodedQuery(original.url.encodedQuery).build()).build())
            }
        }
    }
}
