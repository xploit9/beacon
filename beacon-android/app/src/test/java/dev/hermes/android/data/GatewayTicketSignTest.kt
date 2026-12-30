package dev.hermes.android.data

import dev.hermes.android.core.json
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * J5a (25 Dec): the sign "no ticket was given" is made where the gateway ticket is asked, not guessed from a status later. Red before it: the ticket route answered
 * with a page and a 200 (a proxy, a portal login page) was CanonicalTicketNotJson(200), and answeredBeforeHermes read that class only for 502/503/504 - so the first
 * chat's card stood for good and nothing asked again (M1). The same test held a bare ApiFailure 502/504 as the door, which an RPC error after the create had made
 * (N3). A ticket is what the chat socket is opened with, so no ticket means the create never left, whatever answered.
 *
 * J6a (25 Dec): the sign rides on the failure the answer always was - an answer keeps its class, status and words, and only a page is [CanonicalTicketNotJson] - so
 * the ~40 readers that look at the top of the error read what they read before.
 */
class GatewayTicketSignTest {
    private class Hermes(private val ticketAnswer: Pair<Int, String>, private val canonicalRoute: Boolean = true) : WebSocket.Factory {
        val sockets = AtomicInteger()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null, this) { builder: OkHttpClient.Builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val (status, text) = when {
                    // An older Hermes without the plugin route: the canonical ask is missing and the stock ticket is the one asked.
                    request.url.encodedPath == CANONICAL_TICKET_PATH && !canonicalRoute -> 404 to json("detail" to "Not Found").toString()
                    request.url.encodedPath == CANONICAL_TICKET_PATH || request.url.encodedPath == STOCK_TICKET_PATH -> ticketAnswer
                    else -> 200 to json("ticket" to "fixture-ticket").toString()
                }
                val type = if (text.trimStart().startsWith("<")) "text/html" else "application/json"
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture").body(text.toResponseBody(type.toMediaType())).build()
            }
        }

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            sockets.incrementAndGet()
            throw AssertionError("No chat socket opens without a ticket")
        }
    }

    @Test(timeout = 30_000) fun aTicketAnsweredWithAPageOrWithoutATicketIsTheDoorSoThePageAsksAgain() {
        for (answer in listOf("<!doctype html><html><title>Sign in to the portal</title></html>", json("status" to "ok").toString())) for (canonical in listOf(true, false)) {
            val hermes = Hermes(200 to answer, canonicalRoute = canonical)
            try {
                val error = runBlocking { runCatching { hermes.client.nativeRpc("session.list", json("limit" to 1)) }.exceptionOrNull() }
                assertNotNull("$answer is no ticket, so the ask fails", error)
                assertTrue("the page's own ask may go again by itself: ${error!!.javaClass.simpleName} ${error.message}", answeredBeforeHermes(error))
                assertEquals("it is the connection's own line", APP_CONNECTION_ERROR, appErrorText(error))
                assertEquals("and no socket was opened", 0, hermes.sockets.get())
            } finally { hermes.client.closeNative() }
        }
    }

    @Test(timeout = 20_000) fun aWebAccessTicketRefusalKeepsTheDoorAndUsesItsOneSentence() {
        val hermes = Hermes(503 to json("detail" to "web_access_on").toString())
        try {
            val error = runBlocking { runCatching { hermes.client.nativeRpc("session.list", json("limit" to 1)) }.exceptionOrNull() }
            assertNotNull("the web access refusal surfaces", error)
            assertTrue("web access keeps the kept-chat retry sign", answeredBeforeHermes(error!!))
            assertEquals("web access is not generic busy", false, nativeGatewayBusy(error))
            assertEquals("web access is not the old busy/down refusal", false, gatewayUnavailable(error))
            assertEquals("Turn off Web access in Hermes on your computer, then Beacon connects.", appErrorText(error))
            assertEquals("and no socket was opened", 0, hermes.sockets.get())
        } finally { hermes.client.closeNative() }
    }

    @Test(timeout = 20_000) fun aTicketAnsweredBusyOrDownIsTheDoorAndKeepsItsOwnWords() {
        for ((detail, line) in listOf(
            "Canonical gateway unavailable" to "Hermes is reconnecting. Try again in a moment.",
            "Canonical gateway busy" to "Hermes is busy. Wait a moment and try again.",
        )) {
            val hermes = Hermes(503 to json("detail" to detail).toString())
            try {
                val error = runBlocking { runCatching { hermes.client.nativeRpc("session.list", json("limit" to 1)) }.exceptionOrNull() }
                assertNotNull("$detail is no ticket", error)
                assertTrue("$detail asks again by itself", answeredBeforeHermes(error!!))
                assertEquals("$detail keeps the line it had", line, appErrorText(error))
                assertEquals("and no socket was opened", 0, hermes.sockets.get())
            } finally { hermes.client.closeNative() }
        }
    }

    /** A 429 is Hermes up and busy with its own words: it is not the door. */
    @Test(timeout = 15_000) fun aTicketAnsweredTooManyIsNotTheDoor() {
        val hermes = Hermes(429 to json("detail" to "Too many").toString())
        try {
            val error = runBlocking { runCatching { hermes.client.nativeRpc("session.list", json("limit" to 1)) }.exceptionOrNull() }
            assertNotNull("the ticket was refused", error)
            assertTrue("a refusal is an ApiFailure of its own road: ${error!!.javaClass.simpleName}", error is ApiFailure && error.status == 429)
            assertEquals("it is not the door", false, answeredBeforeHermes(error))
            assertEquals("Hermes is busy. Wait a moment and try again.", appErrorText(error))
        } finally { hermes.client.closeNative() }
    }

    /**
     * J6a: a caller reads the ticket's own 503 at the top of the error as it always did - the class, its status and its words - on both roads to a ticket, and the
     * failure only carries the sign that says the create never left. Red before the repair: the 503 reached the caller as an IOException that was no ApiFailure, so
     * every reader that does not walk the cause read a lost answer and a broken line.
     */
    @Test(timeout = 30_000) fun aTickets503KeepsItsClassStatusAndWordsOnBothTicketPaths() {
        for (canonical in listOf(true, false)) {
            val hermes = Hermes(503 to json("detail" to "Hermes is restarting").toString(), canonicalRoute = canonical)
            val road = if (canonical) "the canonical ticket" else "the stock ticket"
            try {
                val error = runBlocking { runCatching { hermes.client.nativeRpc("session.list", json("limit" to 1)) }.exceptionOrNull() }
                assertTrue("$road answered 503 and the caller reads an ApiFailure of it: ${error?.javaClass?.simpleName} ${error?.message}", error is ApiFailure && error.status == 503)
                assertTrue("$road gave no ticket, so a create that met it made no chat", answeredBeforeHermes(error!!))
                assertEquals("$road keeps the line the 503 always had", "Hermes is reconnecting. Try again in a moment.", appErrorText(error))
                assertEquals("$road opened no socket", 0, hermes.sockets.get())
            } finally { hermes.client.closeNative() }
        }
    }
}
