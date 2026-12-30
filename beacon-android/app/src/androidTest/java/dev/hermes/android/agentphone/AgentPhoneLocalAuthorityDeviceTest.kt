package dev.hermes.android.agentphone

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.NativePairing
import dev.hermes.android.preferences
import dev.hermes.android.ui.AgentPhoneLiveView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class AgentPhoneLocalAuthorityDeviceTest {
    private enum class Change { Replacement, AnotherAccount, SignOut, Unlink }

    @Test fun settingsWatchUsesThePhoneProfileFromTheActivityIntent() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val origin = "https://viewer-scope-${System.nanoTime()}.invalid"
        val owner = "synthetic-phone-profile-owner"
        val auth = AuthContext(origin, emptyList(), owner, "atlas", backend = "hermes-dashboard",
            bearer = NativeBearerRecord("synthetic-profile-session", "synthetic-profile-renewal", 4_000_000_000,
                origin, owner, "atlas", "basic", 1))
        val phone = auth.scope().copy(profile = "vega")
        val originKey = stringPreferencesKey("origin")
        val priorOrigin = app.preferences.data.first()[originKey]
        check(app.auth.read(origin).owner.isBlank())
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val monitor = instrumentation.addMonitor(AgentPhoneActivity::class.java.name, null, false)
        var activity: AgentPhoneActivity? = null
        try {
            app.auth.persist(auth)
            app.preferences.edit { it[originKey] = origin }
            val intent = AgentPhoneLiveView.intent(app, auth.scope().session("atlas-chat"), phone)
            assertNull(intent.getStringExtra(AgentPhoneActivity.EXTRA_CONVERSATION))
            app.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            val launched = requireNotNull(instrumentation.waitForMonitorWithTimeout(monitor, 15_000) as? AgentPhoneActivity) {
                "The Agent Phone viewer did not open"
            }
            activity = launched
            val viewer = withContext(Dispatchers.Main) { ViewModelProvider(launched)[AgentPhoneViewModel::class.java] }
            val client = withTimeout(5_000) { requireNotNull(viewer.client()) }
            assertEquals(phone, client.scope)
            assertEquals("atlas", app.auth.read(origin).profile)
        } finally {
            instrumentation.removeMonitor(monitor)
            activity?.let { opened -> withContext(Dispatchers.Main) { opened.finish() } }
            app.preferences.edit { if (priorOrigin == null) it.remove(originKey) else it[originKey] = priorOrigin }
            app.auth.remove(origin)
        }
    }

    @Test fun aSameAccountReplacementKeepsTheSocketAndDiscardsTheHeldPoll() = changeWhileViewing(Change.Replacement)
    @Test fun aDifferentAccountClosesTheHealthyViewer() = changeWhileViewing(Change.AnotherAccount)
    @Test fun signingOutClosesTheHealthyViewer() = changeWhileViewing(Change.SignOut)
    @Test fun unlinkingClosesTheHealthyViewer() = changeWhileViewing(Change.Unlink)

    private fun changeWhileViewing(change: Change) = runBlocking {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val server = MockWebServer()
        val loopback = InetAddress.getByName("127.0.0.1")
        val heldPoll = CompletableDeferred<Unit>()
        val releasePoll = CountDownLatch(1)
        val opened = CompletableDeferred<WebSocket>()
        val closed = CompletableDeferred<Int>()
        val nextFrameAck = CompletableDeferred<Unit>()
        val socketCount = AtomicInteger()
        val tickets = AtomicInteger()
        val nextPolls = AtomicInteger()
        val jpeg = ByteArrayOutputStream().use { buffer ->
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 80, buffer)); buffer.toByteArray() }
            finally { bitmap.recycle() }
        }
        fun frame(seq: Int): ByteString = (byteArrayOf(1, 0, 0, 0, seq.toByte(), 0, 2, 0, 2, 0) + jpeg).toByteString()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val target = request.requestLine.split(' ')[1]
                val path = target.toHttpUrlOrNull()?.encodedPath ?: target.substringBefore('?')
                return when (path) {
                    "/api/plugins/beacon/devices/link" -> MockResponse().setBody("""{"device_id":"synthetic-viewer-phone"}""")
                    ViewProtocol.TICKET_PATH -> {
                        tickets.incrementAndGet()
                        MockResponse().setBody(json("ticket" to "synthetic-viewer-ticket", "path" to ViewProtocol.SOCKET_PATH,
                            "subprotocol" to ViewProtocol.SUBPROTOCOL).toString())
                    }
                    ViewProtocol.SOCKET_PATH -> MockResponse().setHeader("Sec-WebSocket-Protocol", ViewProtocol.SUBPROTOCOL)
                        .withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                socketCount.incrementAndGet()
                                webSocket.send(frame(1))
                                opened.complete(webSocket)
                            }
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                if (text == """{"t":"ack","seq":2}""") nextFrameAck.complete(Unit)
                            }
                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                closed.complete(code)
                                webSocket.close(code, null)
                            }
                        })
                    ViewProtocol.PHONE_PATH -> when (request.getHeader("Authorization")) {
                        "Bearer synthetic-viewer-old" -> {
                            heldPoll.complete(Unit)
                            check(releasePoll.await(12, TimeUnit.SECONDS))
                            MockResponse().setBody("""{"phone":"off"}""")
                        }
                        "Bearer synthetic-viewer-new" -> {
                            nextPolls.incrementAndGet()
                            MockResponse().setBody("""{"phone":"on"}""")
                        }
                        else -> MockResponse().setResponseCode(401)
                    }
                    else -> MockResponse().setResponseCode(404).setBody(json("detail" to "Unexpected fixture route: $path").toString())
                }
            }
        }
        server.start(loopback, 0)
        val origin = "https://viewer-${server.port}.example"
        fun auth(owner: String, signIn: String, issued: Long) = AuthContext(origin, emptyList(), owner, backend = "hermes-dashboard",
            bearer = NativeBearerRecord("synthetic-viewer-$signIn", "synthetic-refresh-$signIn", 4_000_000_000,
                origin, owner, "default", "basic", issued))
        val original = auth("synthetic-owner", "old", 1)
        val owner = original.scope()
        val clients = mutableListOf<BeaconClient>()
        fun client(saved: AuthContext): BeaconClient = BeaconClient(saved, app.auth, persistContext = false) { builder ->
            // The debug app permits HTTP for 10.0.2.2. The explicit proxy routes both requests and upgrades to the in-process server.
            builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, server.port)))
            builder.addInterceptor { chain ->
                val request = chain.request()
                val url = request.url.newBuilder().scheme("http").host("10.0.2.2").port(server.port).build()
                chain.proceed(request.newBuilder().url(url).build())
            }
        }.also(clients::add)
        val sessionScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        val originKey = stringPreferencesKey("origin")
        val priorOrigin = app.preferences.data.first()[originKey]
        val transport = LazyViewTransport(watching = true, app = app) {
            val saved = withContext(Dispatchers.IO) { app.auth.read(origin) }
            saved.takeIf { it.scope().sameAccount(owner) }?.let { current ->
                clients.lastOrNull()?.takeIf { it.capturedSignInAdmission() === current.signInAdmission } ?: client(current)
            }
        }
        val decoder = FrameDecoder()
        val session = ViewSession(transport, decoder, sessionScope, finishFrames = decoder::close)
        try {
            app.auth.persist(original)
            app.preferences.edit { it[originKey] = origin }
            assertEquals("synthetic-viewer-phone", NativePairing.link(app, client(app.auth.read(origin))))
            withContext(Dispatchers.Main.immediate) { session.open() }
            withTimeout(10_000) { session.ui.first { it.phase == ViewPhase.Live && it.hasFrame } }
            val socket = withTimeout(5_000) { opened.await() }
            val version = withContext(Dispatchers.Main.immediate) { checkNotNull(decoder.shown.value).version }
            val poll = async(Dispatchers.Main.immediate) { runCatching { transport.phoneNow() } }
            try {
                withTimeout(5_000) { heldPoll.await() }
                when (change) {
                    Change.Replacement -> app.auth.persist(auth(owner.owner, "new", 2))
                    Change.AnotherAccount -> app.auth.persist(auth("another-synthetic-owner", "new", 2))
                    Change.SignOut -> app.auth.remove(origin)
                    Change.Unlink -> NativePairing.clearDeviceId(app, owner)
                }
                if (change == Change.Replacement) {
                    releasePoll.countDown()
                    assertTrue("the held old poll was discarded", withTimeout(5_000) { poll.await() }.isFailure)
                    assertEquals("on", withContext(Dispatchers.Main.immediate) { transport.phoneNow().phone })
                    assertEquals(1, nextPolls.get())
                    assertTrue("the same socket can still send frames", socket.send(frame(2)))
                    withTimeout(5_000) { nextFrameAck.await() }
                    assertEquals(ViewPhase.Live, session.phaseNow)
                    assertEquals(version + 1, withContext(Dispatchers.Main.immediate) { decoder.shown.value?.version })
                    assertFalse("the original socket stayed open", closed.isCompleted)
                } else {
                    assertNotNull("local $change must close a healthy viewer while its old poll is held",
                        withTimeoutOrNull(5_000) { session.ui.first { it.phase == ViewPhase.Closed } })
                    assertFalse(session.ui.value.hasFrame)
                    assertFalse(withContext(Dispatchers.Main.immediate) { session.key("back") })
                    assertEquals(ViewProtocol.CLOSE_DONE, withTimeout(5_000) { closed.await() })
                    assertNull(withContext(Dispatchers.Main.immediate) { decoder.shown.value })
                    releasePoll.countDown()
                    assertTrue("the retired viewer dropped its old poll", withTimeout(5_000) { poll.await() }.isFailure)
                }
                assertEquals(1, tickets.get())
                assertEquals(1, socketCount.get())
            } finally { releasePoll.countDown() }
        } finally {
            releasePoll.countDown()
            withContext(Dispatchers.Main.immediate) { session.dispose(); sessionScope.cancel() }
            clients.forEach { it.http.connectionPool.evictAll() }
            server.shutdown()
            app.auth.remove(origin)
            app.preferences.edit { if (priorOrigin == null) it.remove(originKey) else it[originKey] = priorOrigin }
            val key = NativePairing.accountKey(owner)
            app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE).edit().remove(key)
                .remove("unlinked:${key.removePrefix("device:")}").commit()
        }
    }
}
