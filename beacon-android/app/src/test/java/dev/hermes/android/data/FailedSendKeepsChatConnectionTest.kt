package dev.hermes.android.data

import dev.hermes.android.FILE_NOT_SENT_OUTCOME
import dev.hermes.android.LINK_RETRY_PAUSES_MS
import dev.hermes.android.OFFLINE_OUTBOX_KIND
import dev.hermes.android.OFFLINE_OUTCOME
import dev.hermes.android.QUEUED_OUTBOX_KIND
import dev.hermes.android.QueueBoxAction
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import dev.hermes.android.linkCouldNotCarry
import dev.hermes.android.nextLinkTryPause
import dev.hermes.android.nextOutboxToSend
import dev.hermes.android.nextRefusedSocketPause
import dev.hermes.android.push.outboxJobRow
import dev.hermes.android.queueBoxSaysNotSent
import dev.hermes.android.refusalOver
import dev.hermes.android.refusedWithItsOwnWords
import dev.hermes.android.ui.QueueRowLook
import dev.hermes.android.ui.SOCKET_REFUSED_LINE
import dev.hermes.android.ui.queueRowAction
import dev.hermes.android.ui.queueRowLook
import dev.hermes.android.ui.queueRowNote
import dev.hermes.android.waitingForConnection
import dev.hermes.android.WaitingTries
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * CHAT-121 follow-up 11 (backlog 82). Follow-up 10's cut, window 4: a send that failed on the chat's own client closed the chat's socket
 * (NativeOperations.call closed its client after every call), so the chat had no socket for 7 s. A failed send now leaves the chat's own connection as it
 * is; a detached client, whose socket is the send's alone, still closes it. And the pure rules of a send the link could not carry.
 */
class FailedSendKeepsChatConnectionTest {
    private class Hermes : WebSocket.Factory {
        val sockets = AtomicInteger()
        val prompts = AtomicInteger()
        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null, this) { builder ->
            builder.addInterceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                val ticket = path == CANONICAL_TICKET_PATH
                val body = if (ticket) json("detail" to "Not Found") else json("ticket" to "fixture-ticket")
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (ticket) 404 else 200).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
        }

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            sockets.incrementAndGet()
            val socket = object : WebSocket {
                override fun request() = request
                override fun queueSize() = 0L
                override fun cancel() = Unit
                override fun close(code: Int, reason: String?) = true
                override fun send(bytes: ByteString) = false
                override fun send(text: String): Boolean {
                    val frame = JSONObject(text)
                    val id = frame.getString("id")
                    val params = frame.getJSONObject("params")
                    if (frame.getString("method") == "prompt.submit") {
                        prompts.incrementAndGet()
                        listener.onMessage(this, json("jsonrpc" to "2.0", "id" to id, "error" to json("code" to 4009, "message" to "Fixture refused the prompt")).toString())
                        return true
                    }
                    val result = when (frame.getString("method")) {
                        "session.resume" -> json("session_id" to "runtime-a", "session_key" to "stored-a", "message_count" to 0, "messages" to JSONArray(), "info" to json("model" to "fixture-model"))
                        "session.events.since" -> json("epoch" to "fixture-epoch", "latest_seq" to 0, "events" to JSONArray())
                        "session.active_list" -> json("sessions" to JSONArray().put(json("id" to "runtime-a", "session_key" to "stored-a", "status" to "idle")))
                        "session.list" -> json("sessions" to JSONArray())
                        else -> JSONObject()
                    }
                    listener.onMessage(this, json("jsonrpc" to "2.0", "id" to id, "result" to result).toString())
                    return true
                }
            }
            listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Fixture").build())
            listener.onMessage(socket, json("jsonrpc" to "2.0", "method" to "event", "params" to json("type" to "gateway.ready", "payload" to json())).toString())
            return socket
        }
    }

    @Test(timeout = 15_000) fun aSendThatFailsOnTheChatsOwnClientLeavesItsConnectionOpenAndADetachedOneClosesItsOwn() = runBlocking {
        for (own in listOf(true, false)) {
            val hermes = Hermes()
            val sender = if (own) hermes.client else hermes.client.detached()
            try {
                val failed = runCatching { sender.post("/api/chat/start", json("session_id" to "stored-a", "message" to "Synthetic prompt", "client_request_id" to "submission-a")) }.exceptionOrNull()
                assertNotNull("The send failed", failed)
                assertEquals(1, hermes.prompts.get())
                assertEquals(1, hermes.sockets.get())
                // The next request of the same client: on the chat's own client it rides the connection the failed send left open.
                sender.nativeRpc("session.list", json("limit" to 1))
                assertEquals(if (own) "the chat's connection stayed open" else "the detached send closed its own socket", if (own) 1 else 2, hermes.sockets.get())
            } finally { sender.closeNative(); hermes.client.closeNative() }
        }
    }

    @Test fun onlyAFailureOfTheLinkWhileHermesAnswersIsASendTheLinkCouldNotCarry() {
        val timedOut = NativeTurnNotSent("Couldn't open the chat. Your message is kept.", java.io.IOException("Native connection admission timed out"))
        val dropped = NativeTurnNotSent("Native connection changed before the request")
        val refusedByHermes = NativeTurnNotSent("Couldn't open the chat. Your message is kept.", ApiFailure(4001, "session not found"))
        val noCause = NativeTurnNotSent("Couldn't open the chat. Your message is kept.")
        assertTrue(linkCouldNotCarry(timedOut))
        assertTrue(linkCouldNotCarry(dropped))
        // Follow-up 11's first live block: the ticket's request waited behind the queue and came back expired by the phone's clock.
        assertTrue(linkCouldNotCarry(NativeTurnNotSent("Couldn't open the chat. Your message is kept.", IllegalStateException("Canonical gateway ticket expired"))))
        assertFalse("another identity check is not the link", linkCouldNotCarry(NativeTurnNotSent("Couldn't open the chat. Your message is kept.", IllegalStateException("Native identity changed during ticket admission"))))
        assertFalse("Hermes' own refusal", linkCouldNotCarry(refusedByHermes))
        assertFalse("nothing says it was the link", linkCouldNotCarry(noCause))
        assertFalse("a file that could not get through has its own rule", linkCouldNotCarry(AttachmentStalled(java.io.IOException("lost"))))
        assertFalse("a refusal with its own words", linkCouldNotCarry(NativeTurnNotSent("The model changed. Pick this message's model to send it.")))
        assertFalse("not a send that never left", linkCouldNotCarry(java.io.IOException("Native connection admission timed out")))
        // perf-g: a sign-in refresh that ran past its wait binds the chat no more than a slow gateway does, so the words wait in the box.
        val slowRefresh = NativeTurnNotSent("Couldn't open the chat. Your message is kept.", SignInRefreshSlow())
        assertTrue("a slow sign-in refresh queues the send instead of refusing it", linkCouldNotCarry(slowRefresh))
        assertFalse("and it is no refusal with its own words", refusedWithItsOwnWords(slowRefresh))
    }

    @Test fun aSendTheLinkCouldNotCarryGoesAgainTwiceThenWaitsForSend() {
        assertEquals(3, ATTACHMENT_STALL_TRIES)
        assertEquals(LINK_RETRY_PAUSES_MS[0], nextLinkTryPause(1))
        assertEquals(LINK_RETRY_PAUSES_MS[1], nextLinkTryPause(2))
        assertNull("three tries in all, as a file's", nextLinkTryPause(3))
        assertNull(nextLinkTryPause(4))
    }

    /** Row 512: Hermes answers everything but refuses the chat's socket for good; the message waits it out instead of becoming "Not sent". */
    @Test fun aChatSocketRefusedAtTheDoorIsWaitedOutAMinuteAtMostAndNeverGivenUp() {
        val refused = NativeTurnNotSent("Couldn't open the chat. Your message is kept.",
            NativeAdmissionRefused(403, java.net.ProtocolException("Expected HTTP 101 response but was '403'"), 20))
        assertTrue("the refusal is a send the link could not carry", linkCouldNotCarry(refused))
        assertTrue(socketRefusedAtTheDoor(refused))
        assertTrue("a 503 at the door reads the same", socketRefusedAtTheDoor(NativeAdmissionRefused(503, java.io.IOException("upgrade"), 40)))
        // J7: the sign decides, not a list of statuses. What stands in front of a Hermes that is not running (502), one that gave up (504) and one that
        // answered an error (500) turned this socket away before any frame was sent, exactly as a 403 does, so the message waits those out too.
        for (status in listOf(500, 502, 504)) assertTrue("$status at the door", socketRefusedAtTheDoor(NativeAdmissionRefused(status, java.io.IOException("upgrade"), 4_000)))
        assertFalse("429 is Hermes up and busy, which has its own words", socketRefusedAtTheDoor(NativeAdmissionRefused(429, java.io.IOException("upgrade"), 30)))
        assertFalse("401 is the sign-in's own answer", socketRefusedAtTheDoor(NativeAdmissionRefused(401, java.io.IOException("upgrade"), 30)))
        assertFalse("nothing was refused at the door", socketRefusedAtTheDoor(java.io.IOException("Native connection admission timed out")))
        assertEquals("the pauses grow to a minute", listOf(5_000L, 15_000L, 30_000L, 60_000L, 60_000L),
            (1..5).map { nextRefusedSocketPause(it) })
        assertEquals("and stay there: a refusal that lasts is waited out", 60_000L, nextRefusedSocketPause(99))
        assertNull("the link's own tries still stop at three", nextLinkTryPause(3))
    }

    /**
     * J1 (25 Dec), J7 (25 Dec): a socket Hermes turned away at the door is no unreachable Hermes, so the line says the status it answered - the same line a
     * ticket answered that status says - and sends nobody to look at his own Wi-Fi. Only a 403 (the plugin itself refusing this profile) keeps the door's
     * words: a 502 from what stands in front of a Hermes that is not running reads "Hermes is reconnecting", never "Hermes refuses the connection".
     */
    @Test fun aSocketRefusedAtTheDoorSaysItsStatusAndNoLongerHowLongItTook() {
        assertEquals(APP_REFUSED_ERROR, appErrorText(java.io.IOException("Native connection interrupted",
            NativeAdmissionRefused(403, java.net.ProtocolException("Expected HTTP 101 response but was '403'"), 20))))
        assertEquals("Hermes is reconnecting. Try again in a moment.", appErrorText(java.io.IOException("Native connection interrupted",
            NativeAdmissionRefused(502, java.io.IOException("upgrade"), 4_000))))
        for (status in listOf(500, 503, 504)) assertEquals("$status reads as a ticket answered it", apiFailureText(status, ""),
            appErrorText(java.io.IOException("Native connection interrupted", NativeAdmissionRefused(status, java.io.IOException("upgrade"), 40))))
        assertEquals("a quick 503 and a lasting one are one answer now", apiFailureText(503, ""),
            appErrorText(java.io.IOException("Native connection interrupted", NativeAdmissionRefused(503, java.io.IOException("upgrade"), 4_000))))
        assertEquals("Hermes up and busy keeps its own words", apiFailureText(429, ""),
            appErrorText(NativeAdmissionRefused(429, java.io.IOException("upgrade"), 20)))
    }

    /**
     * Row 512 repair2 (point 1): refused at the door three times, then a try the link did not carry (a Hermes restart, read as the link's own failure),
     * then three ordinary link failures: always a pause, never "Not sent". The uncarried try used to take the id out of the memory, so the next failure
     * found the link's tries spent and the message was given up.
     */
    @Test fun aRefusedMessageIsWaitedOutAfterATryTheLinkCouldNotCarry() {
        val tries = WaitingTries()
        assertEquals("refused three times", listOf(5_000L, 15_000L, 30_000L), (1..3).map { tries.count("s", 403) })
        assertTrue(tries.refused("s"))
        assertNull("a try the link did not carry plans no pause", tries.count("s", null, carried = false))
        assertFalse("and takes the reason away", tries.refused("s"))
        assertEquals("the memory stays: three link failures are each waited out", listOf<Long?>(60_000L, 60_000L, 60_000L),
            (1..3).map { tries.count("s", null) })
        assertFalse("a link failure is no refusal, so no row says it refuses", tries.refused("s"))
    }

    /** Row 512 repair2 (point 1): a message that was never refused keeps the link's own three tries, as a file's. */
    @Test fun aMessageNeverRefusedKeepsTheLinksThreeTries() {
        val tries = WaitingTries()
        assertEquals(LINK_RETRY_PAUSES_MS[0], tries.count("plain", null))
        assertEquals(LINK_RETRY_PAUSES_MS[1], tries.count("plain", null))
        assertNull("three tries in all, as before", tries.count("plain", null))
        assertNull(tries.count("plain", null))
        assertFalse(tries.refused("plain"))
    }

    /** Row 512 repair2 (point 1): forgetting a message begins its count anew, and dropping the reason still waits the message out. */
    @Test fun forgettingAMessageBeginsAnewAndDroppingTheReasonKeepsTheWait() {
        val tries = WaitingTries()
        repeat(3) { tries.count("s", 403) }
        assertTrue(tries.counted("s"))
        tries.forget("s")
        assertFalse("it went: no reason", tries.refused("s"))
        assertFalse("and no count", tries.counted("s"))
        assertEquals("sent again, it begins its own count", LINK_RETRY_PAUSES_MS[0], tries.count("s", null))
        repeat(2) { tries.count("s", 403) }
        tries.dropReasons()
        assertFalse("Hermes answered: no row says it refuses", tries.refused("s"))
        assertEquals("and the message is still waited out", 60_000L, tries.count("s", null))
    }

    /**
     * J7's words (25 Dec): only the plugin's own 403, refusing this profile, leaves the row saying Hermes refuses the connection with Check connection beside it.
     * A 500, 502, 503 or 504 at the upgrade is Hermes not running, so the row says Offline and offers no button. Both are waited out by the door's own pauses -
     * 5 s, 15 s, 30 s, then a minute and a minute on - so neither is ever given up as "Not sent".
     */
    @Test fun onlyA403AtTheDoorSaysHermesRefusesAndBothAreWaitedOutByTheDoorsPauses() {
        val waiting = QueuedMessage("Synthetic one into a shut door", model = "synthetic-model", provider = "fixture", id = "q1", createdAt = 1L,
            state = "queued", submissionId = "submission-q1", outcome = OFFLINE_OUTCOME)
        val refused = WaitingTries()
        assertEquals("a 403 is waited out by the door's pauses", listOf(5_000L, 15_000L, 30_000L, 60_000L, 60_000L),
            (1..5).map { refused.count("refused", 403) })
        assertTrue("and its row says why: the plugin itself refused this profile", refused.refused("refused"))
        assertEquals("the door's own line", listOf(SOCKET_REFUSED_LINE), queueRowNote(waiting, refused = refused.refused("refused")))
        assertEquals("with Check connection beside it", QueueBoxAction.CheckConnection,
            queueRowAction(waiting, replying = false, question = false, refused = refused.refused("refused")))
        val down = WaitingTries()
        assertEquals("a 502 at the upgrade keeps the same pauses", listOf(5_000L, 15_000L, 30_000L, 60_000L, 60_000L),
            (1..5).map { down.count("down", 502) })
        assertFalse("but that is Hermes not running, not Hermes refusing", down.refused("down"))
        assertEquals("so its row says Offline", listOf("Offline"), queueRowNote(waiting, refused = down.refused("down")))
        assertEquals("and offers no button", QueueBoxAction.None,
            queueRowAction(waiting, replying = false, question = false, refused = down.refused("down")))
        for (status in listOf(500, 503, 504)) {
            val other = WaitingTries()
            repeat(4) { other.count("$status", status) }
            assertFalse("$status is Hermes not running too", other.refused("$status"))
        }
        val lasting403 = WaitingTries()
        assertTrue("a refusal that lasts is never Not sent: twenty tries, twenty pauses", (1..20).all { lasting403.count("lasting403", 403) != null })
        val lasting502 = WaitingTries()
        assertTrue("and a Hermes that stays down is waited out the same", (1..20).all { lasting502.count("lasting502", 502) != null })
    }

    /**
     * Row 512's last point: the look answers that a turn runs, so the message Hermes once refused is an ordinary one waiting behind it — and on the real
     * store that stands the chat in the queued list, where the phone's own sender still takes it if Beacon is left or ended while the turn runs.
     */
    @Test fun aRefusalTheLookEndedWaitsBehindTheTurnAndThePhonesOwnSenderStillTakesIt() = runBlocking<Unit> {
        val words = "Synthetic refused upgrade"
        val refused = QueuedMessage(words, model = "synthetic-model", provider = "fixture", id = "q1", createdAt = 1L,
            state = "queued", submissionId = "submission-q1", outcome = OFFLINE_OUTCOME)
        assertEquals("while it waits for the link, its row says so", listOf(SOCKET_REFUSED_LINE), queueRowNote(refused, refused = true))
        val ended = refused.refusalOver()
        assertFalse("the look reached Hermes, so the row no longer waits for the link", ended.waitingForConnection())
        assertEquals("it is an ordinary waiting row", QueueRowLook.Waiting, queueRowLook(ended))
        assertEquals("with its words and no line at all", emptyList<String>(), queueRowNote(ended, refused = true))
        assertFalse("and nothing says Not sent", queueBoxSaysNotSent(ended))
        assertEquals("its Steer is back", QueueBoxAction.Steer, queueRowAction(ended, replying = true, question = false))
        // A row on its way, and a file that could not get through, are no message waiting for the link and keep what they are.
        assertEquals(refused.copy(state = "sending"), refused.copy(state = "sending").refusalOver())
        assertEquals(refused.copy(outcome = FILE_NOT_SENT_OUTCOME), refused.copy(outcome = FILE_NOT_SENT_OUTCOME).refusalOver())

        val store = InMemoryProjectionCache()
        val owner = Scope("https://cache.example", "owner-row-512", "default", nativeProvider = "fixture")
        val chat = owner.session("chat-a")
        store.cache.changeBox(chat) { Draft(queued = listOf(refused)) }
        assertTrue("the refusal stands in the offline list the job scans", chat.session in store.cache.outboxChats(owner, OFFLINE_OUTBOX_KIND))
        assertFalse("and not yet in the queued one", chat.session in store.cache.outboxChats(owner, QUEUED_OUTBOX_KIND))
        // The drain's own write: BeaconViewModel.drainQueued → updateQueued → changeBox with the row the look ended the refusal for.
        store.cache.changeBox(chat) { box -> box?.copy(queued = box.queued.map(QueuedMessage::refusalOver)) }
        val saved = Draft.decodeStored(store.read(chat, "draft")!!)
        assertTrue("the chat now stands in the queued list", chat.session in store.cache.outboxChats(owner, QUEUED_OUTBOX_KIND))
        assertEquals("the phone's own sender takes it", "q1", outboxJobRow(saved)?.id)
        assertEquals("and so does the open chat's own head", "q1", nextOutboxToSend(saved)?.id)
    }
}
