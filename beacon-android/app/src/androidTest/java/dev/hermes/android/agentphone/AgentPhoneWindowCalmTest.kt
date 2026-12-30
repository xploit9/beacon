package dev.hermes.android.agentphone

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import dev.hermes.android.BeaconApplication
import dev.hermes.android.core.json
import dev.hermes.android.data.AuthContext
import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.NativeBearerRecord
import dev.hermes.android.data.NativePairing
import dev.hermes.android.preferences
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString.Companion.toByteString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy

class AgentPhoneWindowCalmTest {
    @get:Rule val compose = createEmptyComposeRule()

    /**
     * 320: the window of its own never read the saved switches, so its live dot breathed on under Calm motion. The switch is saved
     * here under the assistant's profile, with an older "moving" record under the chosen one: what a start on the Beacon tab leaves.
     */
    @Test fun theRealWindowsLiveDotHoldsStillUnderTheSavedCalmSwitch() {
        val app = ApplicationProvider.getApplicationContext<BeaconApplication>()
        val server = MockWebServer()
        val loopback = InetAddress.getByName("127.0.0.1")
        val jpeg = ByteArrayOutputStream().use { buffer ->
            val bitmap = Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888)
            try { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 80, buffer)); buffer.toByteArray() }
            finally { bitmap.recycle() }
        }
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val target = request.requestLine.split(' ')[1]
                return when (target.toHttpUrlOrNull()?.encodedPath ?: target.substringBefore('?')) {
                    "/api/plugins/beacon/devices/link" -> MockResponse().setBody("""{"device_id":"synthetic-calm-phone"}""")
                    ViewProtocol.TICKET_PATH -> MockResponse().setBody(json("ticket" to "synthetic-calm-ticket",
                        "path" to ViewProtocol.SOCKET_PATH, "subprotocol" to ViewProtocol.SUBPROTOCOL).toString())
                    ViewProtocol.SOCKET_PATH -> MockResponse().setHeader("Sec-WebSocket-Protocol", ViewProtocol.SUBPROTOCOL)
                        .withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                webSocket.send((byteArrayOf(1, 0, 0, 0, 1, 0, 2, 0, 2, 0) + jpeg).toByteString())
                            }
                            // Unanswered, the view's close keeps the server from shutting down.
                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
                        })
                    ViewProtocol.PHONE_PATH -> MockResponse().setBody("""{"phone":"on"}""")
                    else -> MockResponse().setResponseCode(404).setBody("""{"detail":"Unexpected fixture route"}""")
                }
            }
        }
        server.start(loopback, 0)
        val origin = "https://viewer-calm-${server.port}.example"
        val auth = AuthContext(origin, emptyList(), "synthetic-calm-owner", backend = "hermes-dashboard",
            bearer = NativeBearerRecord("synthetic-calm-session", "synthetic-calm-renewal", 4_000_000_000,
                origin, "synthetic-calm-owner", "default", "basic", 1))
        val chosen = auth.scope()
        val assistant = chosen.copy(profile = "atlas")
        val originKey = stringPreferencesKey("origin")
        val assistantKey = stringPreferencesKey("assistant_profile")
        val prior = runBlocking { app.preferences.data.first() }
        var client: BeaconClient? = null
        try {
            runBlocking {
                app.auth.persist(auth)
                app.preferences.edit { it[originKey] = origin; it[assistantKey] = "atlas" }
                app.cache.write(chosen, "chat-preferences", json("animate_background" to true).toString(), true)
                Thread.sleep(20)
                app.cache.write(assistant, "chat-preferences", json("animate_background" to false).toString(), true)
                assertEquals(false, org.json.JSONObject(requireNotNull(app.cache.read(assistant, "chat-preferences"))).getBoolean("animate_background"))
                // The debug app permits HTTP for 10.0.2.2. The explicit proxy routes requests and upgrades to the in-process server.
                client = BeaconClient(app.auth.read(origin), app.auth, persistContext = false) { builder ->
                    builder.proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress(loopback, server.port)))
                    builder.addInterceptor { chain ->
                        val request = chain.request()
                        val url = request.url.newBuilder().scheme("http").host("10.0.2.2").port(server.port).build()
                        chain.proceed(request.newBuilder().url(url).build())
                    }
                }
                assertEquals("synthetic-calm-phone", NativePairing.link(app, requireNotNull(client)))
            }
            compose.mainClock.autoAdvance = false
            ActivityScenario.launch(AgentPhoneActivity::class.java).use { scenario ->
                // The view model connects while it is being built, before a test can reach it: hand it the sign-in whose requests
                // reach the in-process server and try again, until the view is live.
                val signedIn = AgentPhoneViewModel::class.java.getDeclaredField("signedIn").apply { isAccessible = true }
                var phase: ViewPhase? = null
                var retryAt = 0L
                val until = SystemClock.elapsedRealtime() + 40_000
                while (compose.onAllNodesWithTag("agent-phone-live").fetchSemanticsNodes().isEmpty()) {
                    check(SystemClock.elapsedRealtime() < until) { "The window never went live: $phase" }
                    if (SystemClock.elapsedRealtime() >= retryAt) {
                        retryAt = SystemClock.elapsedRealtime() + 3_000
                        scenario.onActivity { activity ->
                            val model = ViewModelProvider(activity)[AgentPhoneViewModel::class.java]
                            signedIn.set(model, client)
                            phase = model.session.ui.value.phase
                            model.session.retry()
                        }
                    }
                    compose.mainClock.advanceTimeBy(100)
                    Thread.sleep(50)
                }
                // The saved record is read off the main thread; then the pill has time to arrive and finish its one calm cycle.
                Thread.sleep(1_000)
                compose.mainClock.advanceTimeBy(5_000)
                fun dot() = compose.onNodeWithTag("agent-phone-live").captureToImage().asAndroidBitmap()
                val first = dot()
                repeat(4) {
                    compose.mainClock.advanceTimeBy(450)
                    assertTrue("the real window's dot holds still under the saved Calm switch", first.sameAs(dot()))
                }
            }
        } finally {
            client?.http?.connectionPool?.evictAll()
            // A teardown that cannot finish must never replace the result of the check above.
            runCatching { server.shutdown() }
            runBlocking {
                app.cache.delete(chosen, "chat-preferences")
                app.cache.delete(assistant, "chat-preferences")
                app.auth.remove(origin)
                app.preferences.edit {
                    if (prior[originKey] == null) it.remove(originKey) else it[originKey] = prior[originKey]!!
                    if (prior[assistantKey] == null) it.remove(assistantKey) else it[assistantKey] = prior[assistantKey]!!
                }
            }
            val key = NativePairing.accountKey(chosen)
            app.getSharedPreferences("native-pairing", Context.MODE_PRIVATE).edit().remove(key)
                .remove("unlinked:${key.removePrefix("device:")}").commit()
        }
    }
}
