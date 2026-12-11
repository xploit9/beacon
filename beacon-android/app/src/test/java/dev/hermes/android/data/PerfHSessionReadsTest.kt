package dev.hermes.android.data

import dev.hermes.android.core.json
import dev.hermes.android.core.rows
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** perf-h: the chat open's three Hermes reads leave together, and voice history keeps its own cap. */
class PerfHSessionReadsTest {
    private class Fixture(private val hangVoice: Boolean = false, private val holdTranscript: Boolean = true) : WebSocket.Factory {
        val metaHeld = CountDownLatch(1)
        val messagesHeld = CountDownLatch(1)
        val voiceStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val heldVoiceCancelled = CountDownLatch(1)

        val client = BeaconClient(AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"), null, this) { builder ->
            builder.addInterceptor(Interceptor { chain ->
                val path = chain.request().url.encodedPath
                val (code, body) = when {
                    path == "/api/sessions/stored-a" -> {
                        metaHeld.countDown()
                        if (holdTranscript) await(release)
                        200 to json("id" to "stored-a", "session_id" to "stored-a", "profile" to "default",
                            "title" to "Fixture chat", "message_count" to 2)
                    }
                    path == "/api/sessions/stored-a/messages" -> {
                        messagesHeld.countDown()
                        if (holdTranscript) await(release)
                        200 to json("session_id" to "stored-a", "profile" to "default",
                            "messages" to JSONArray().put(json("id" to 1L, "role" to "user", "content" to "Q"))
                                .put(json("role" to "assistant", "content" to "A")),
                            "pagination" to json("returned" to 2))
                    }
                    path.endsWith("/voice-history") -> {
                        voiceStarted.countDown()
                        if (hangVoice) {
                            while (!chain.call().isCanceled()) Thread.sleep(10)
                            heldVoiceCancelled.countDown()
                            throw IOException("fixture: voice archive never answers")
                        }
                        if (holdTranscript) await(release)
                        200 to json("session_id" to "stored-a", "profile" to "default", "events" to JSONArray())
                    }
                    path == "/api/auth/ws-ticket" -> 200 to json("ticket" to "fixture-ticket")
                    else -> 404 to json("detail" to "Not Found")
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            })
        }

        private fun await(latch: CountDownLatch) {
            check(latch.await(10, TimeUnit.SECONDS)) { "fixture: nothing released the read" }
        }

        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket =
            throw IOException("Passive history must not open the native socket")
    }

    @Test fun metadataMessagesAndVoiceLeaveTogether() = runBlocking {
        val fixture = Fixture()
        try {
            val read = async(Dispatchers.Default) { fixture.client.get("/api/session", mapOf("session_id" to "stored-a")) }
            assertTrue("metadata started", fixture.metaHeld.await(5, TimeUnit.SECONDS))
            assertTrue("messages started while metadata was unanswered", fixture.messagesHeld.await(2, TimeUnit.SECONDS))
            assertTrue("voice history started while the transcript read was unanswered", fixture.voiceStarted.await(2, TimeUnit.SECONDS))
            fixture.release.countDown()
            val transcript = withTimeout(15_000) { read.await() }
            assertEquals(2, transcript.rows("messages").size)
            assertTrue(transcript.getBoolean("voice_transcripts_available"))
        } finally {
            fixture.release.countDown()
            fixture.client.closeNative()
        }
    }

    @Test fun aStalledVoiceArchiveKeepsItsOneAndAHalfSecondCap() = runBlocking {
        val fixture = Fixture(hangVoice = true, holdTranscript = false)
        try {
            val started = System.nanoTime()
            val transcript = withTimeout(10_000) { fixture.client.get("/api/session", mapOf("session_id" to "stored-a")) }
            val elapsedMs = (System.nanoTime() - started) / 1_000_000
            assertEquals(2, transcript.rows("messages").size)
            assertFalse(transcript.getBoolean("voice_transcripts_available"))
            assertTrue("The transcript was not held for the optional archive: $elapsedMs ms", elapsedMs < 6_000)
            assertTrue("The cap cancelled the stalled call", fixture.heldVoiceCancelled.await(5, TimeUnit.SECONDS))
        } finally {
            fixture.release.countDown()
            fixture.client.closeNative()
        }
    }
}
