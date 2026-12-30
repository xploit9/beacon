package dev.hermes.android.ui.terminal

import dev.hermes.android.data.BeaconClient
import dev.hermes.android.data.DeviceRemovedFailure
import dev.hermes.android.data.HERMES_LOOPBACK_SESSION_HEADER
import dev.hermes.android.data.LoopbackSessionRefreshFailed
import dev.hermes.android.data.NativeAuthExpiredException
import dev.hermes.android.data.SignInRefreshSlow
import dev.hermes.android.data.WEB_ACCESS_ON
import dev.hermes.android.data.hermesTicketQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal class BeaconHostTerminalTransport(private val client: BeaconClient, private val closingDevice: String? = null) : HostTerminalTransport {
    private val sockets = client.http.newBuilder()
        .cookieJar(CookieJar.NO_COOKIES)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    override suspend fun ticket(query: Map<String, String>): HostTerminalTicket = withContext(Dispatchers.IO) {
        val profile = query["profile"]?.takeIf { it.isNotBlank() } ?: client.auth.profile
        if (hostTerminalAccount(client.auth, client.scope, signedIn = true) == null) return@withContext HostTerminalTicket.SignedOut
        val payload = hostTerminalTicketBody(query).toString().toRequestBody("application/json; charset=utf-8".toMediaType())
        val request = client.request(
            HOST_TERMINAL_TICKET_PATH,
            hostTerminalTicketQuery(profile),
            method = "POST",
            body = payload,
        ).apply { if (query["action"] == "close") closingDevice?.let { header("X-Beacon-Device-ID", it) } }.build()
        try {
            client.nativeResponse(request, timeoutMillis = 15_000L) { response ->
                val body = runCatching { JSONObject(response.peekBody(16 * 1024L).string()) }.getOrNull()
                val detail = body?.opt("detail") as? String
                when {
                    response.code == 404 && detail == HOST_TERMINAL_UNSUPPORTED_DETAIL -> HostTerminalTicket.Unsupported
                    detail == WEB_ACCESS_ON -> HostTerminalTicket.WebAccessOn
                    response.code == 401 -> HostTerminalTicket.SignedOut
                    response.code == 403 || response.code == 404 -> HostTerminalTicket.Unavailable(retryable = false)
                    response.code in 200..299 -> {
                        val ticket = body?.opt("ticket") as? String
                        if (ticket != null && HOST_TERMINAL_TICKET.matches(ticket) &&
                            body.optString("path") == HOST_TERMINAL_SOCKET_PATH &&
                            body.optString("subprotocol") == HOST_TERMINAL_PROTOCOL &&
                            body.optString("profile") == profile) HostTerminalTicket.Ready(ticket, body.opt("hermes_ticket") as? String)
                        else HostTerminalTicket.Unavailable(retryable = true)
                    }
                    else -> HostTerminalTicket.Unavailable(retryable = true)
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: NativeAuthExpiredException) {
            HostTerminalTicket.SignedOut
        } catch (_: LoopbackSessionRefreshFailed) {
            HostTerminalTicket.SignedOut
        } catch (_: DeviceRemovedFailure) {
            HostTerminalTicket.SignedOut
        } catch (_: SignInRefreshSlow) {
            HostTerminalTicket.Unavailable(retryable = true)
        } catch (_: Exception) {
            HostTerminalTicket.Unavailable(retryable = true)
        }
    }

    override fun dial(query: Map<String, String>, listener: HostTerminalListener): HostTerminalSocket {
        val ticket = query["ticket"].orEmpty()
        val request = client.request(HOST_TERMINAL_SOCKET_PATH, hermesTicketQuery(query["hermes_ticket"]))
            .apply { if (query["action"] == "close") closingDevice?.let { header("X-Beacon-Device-ID", it) } }
            .removeHeader("Authorization").removeHeader(HERMES_LOOPBACK_SESSION_HEADER)
            .header("Sec-WebSocket-Protocol", "$HOST_TERMINAL_PROTOCOL, $HOST_TERMINAL_TICKET_PREFIX$ticket")
            .build()
        val socket = sockets.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = listener.onText(text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.onBinary(bytes.toByteArray())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                listener.onClosing(code, reason)
                webSocket.close(code, null)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                listener.onFailure(response?.code?.takeIf { it != 101 })
            }
        })
        return object : HostTerminalSocket {
            override fun send(bytes: ByteArray) = socket.send(bytes.toByteString())
            override fun send(text: String): Boolean = socket.send(text)
            override fun close() { socket.close(1000, null) }
            override fun cancel() { socket.cancel() }
        }
    }
}
