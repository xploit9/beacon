package dev.hermes.android.data

import dev.hermes.android.core.Scope
import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.core.string
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * REVIEW-DELTA6-129 SHOULD 1: a first message that lands between a failed call start's read and its delete must never be deleted with the chat.
 *
 * Two synthetic gateways behind one client shape:
 * - canonical (the default): session.resume answers the chat's revision and generation, and session.mutate deletes only when both still match
 *   (hermes_state_runtime.py:523-527). A word that lands in between moves the revision and the delete is refused with revision_conflict.
 * - [legacy]: no session authority. session.delete is the only delete and carries no revision, so the row is read again immediately before it.
 */
internal class CallRetireFixture(val legacy: Boolean = false,
                                 private val snapshotRefused: Boolean = false,
                                 private val rowShowsWordLater: Boolean = false) : okhttp3.WebSocket.Factory {
    val methods = CopyOnWriteArrayList<String>()
    val calls = CopyOnWriteArrayList<JSONObject>()
    val rowReads = java.util.concurrent.atomic.AtomicInteger()
    /** How many times the owner's words landed while the retire was running. */
    val wordsLanded = java.util.concurrent.atomic.AtomicInteger()
    private lateinit var listener: WebSocketListener
    private lateinit var socket: WebSocket
    var revision = 3
    var generation = 9
    /** The delete itself is refused, as Hermes answers a revision that moved under it. */
    var refuseDelete = false
    /** A word lands right after the snapshot the delete is fenced on. */
    var wordLandsAfterSnapshot = false
    private var snapshotTaken = false
    private var wordLanded = false
    private val deleted = java.util.concurrent.atomic.AtomicBoolean(false)
    val deletedRow: Boolean get() = deleted.get()

    val client = BeaconClient(
        AuthContext("https://retire-fixture.invalid", emptyList(), "synthetic-owner", "default", backend = "hermes-dashboard", nativeProvider = "fixture"),
        null, this) { builder ->
        builder.addInterceptor { chain ->
            val path = chain.request().url.encodedPath
            if (path == "/api/auth/ws-ticket" && legacy) {
                val body = json("ticket" to "synthetic-legacy-ticket")
                return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
            if (path == CANONICAL_TICKET_PATH && legacy) {
                return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                    .body(json("detail" to "Not Found").toString().toResponseBody("application/json".toMediaType())).build()
            }
            if (path == CANONICAL_TICKET_PATH) {
                val body = json("ticket" to "synthetic-ticket", "path" to CANONICAL_SOCKET_PATH, "profile" to "default", "canonical" to !legacy, "expires_in" to 25, "attach_frame_limit" to 384L * 1024 * 1024, "attach_pieces" to ATTACHMENT_PIECES_FORM)
                return@addInterceptor Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("Synthetic")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            }
            val read = if (path == "/api/sessions/stored-prep") rowReads.incrementAndGet() else 0
            // A send that landed after the first read is there for the re-read the legacy delete makes.
            val count = if (rowShowsWordLater && read >= 2) 1 else 0
            val body = if (path == "/api/sessions/stored-prep")
                json("id" to "stored-prep", "profile" to "default", "message_count" to count, "hidden" to true)
            else json("detail" to "Not Found")
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (path == "/api/sessions/stored-prep") 200 else 404)
                .message("Synthetic").body(body.toString().toResponseBody("application/json".toMediaType())).build()
        }
    }

    override fun newWebSocket(request: okhttp3.Request, listener: WebSocketListener): WebSocket {
        val socket = object : WebSocket {
            override fun request() = request
            override fun queueSize() = 0L
            override fun cancel() = Unit
            override fun close(code: Int, reason: String?) = true
            override fun send(bytes: okio.ByteString) = false
            override fun send(text: String): Boolean {
                val frame = JSONObject(text)
                calls += frame
                val method = frame.getString("method")
                methods += method
                val params = frame.getJSONObject("params")
                val answer = when (method) {
                    "client.capabilities" -> JSONObject()
                    "session.resume" -> {
                        if (wordLandsAfterSnapshot && !snapshotTaken) { snapshotTaken = true; wordsLanded.incrementAndGet() }
                        if (snapshotRefused) json("error" to json("code" to 4001, "message" to "not_found"))
                        else if (legacy) json("session_id" to "runtime-prep", "stored_session_id" to "stored-prep", "session_key" to "stored-prep",
                            "message_count" to 0, "messages" to JSONArray(), "running" to false)
                        else json("session_id" to "stored-prep", "stored_session_id" to "stored-prep", "session_key" to "stored-prep",
                            "revision" to revision, "execution_generation" to generation, "running" to false, "pending" to JSONArray())
                    }
                    "session.mutate" -> {
                        // REVIEW-DELTA6-129 SHOULD 1: a first message lands between the snapshot the fence read and this delete.
                        if (wordLandsAfterSnapshot && snapshotTaken && !wordLanded) { wordLanded = true; revision++ }
                        if (refuseDelete) { snapshotTaken = true }
                        if (refuseDelete || params.getLong("expected_revision") != revision.toLong() || params.getLong("expected_generation") != generation.toLong())
                            json("error" to json("code" to 4090, "message" to "revision_conflict"))
                        else {
                            deleted.set(true)
                            json("session_id" to "stored-prep", "operation" to "delete", "deleted_ids" to JSONArray().put("stored-prep"), "revision" to revision + 1)
                        }
                    }
                    // The app's legacy delete closes the runtime it resumed, then deletes the stored row (NativeOperations.kt:1091-1105).
                    "session.close" -> json("closed" to true)
                    "session.delete" -> {
                        deleted.set(true)
                        json("deleted" to params.getString("session_id"))
                    }
                    else -> json("error" to json("code" to 4001, "message" to "unsupported_projection"))
                }
                listener.onMessage(this, json("jsonrpc" to "2.0", "id" to frame.getString("id")).apply {
                    if (answer.has("error")) put("error", answer.getJSONObject("error")) else put("result", answer)
                }.toString())
                return true
            }
        }
        this.listener = listener
        this.socket = socket
        listener.onOpen(socket, Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(101).message("Synthetic").build())
        listener.onMessage(socket, json("jsonrpc" to "2.0", "method" to "event", "params" to json("type" to "gateway.ready",
            "payload" to json("session_authority" to !legacy))).toString())
        return socket
    }

    fun attach() = runBlocking { client.nativeSession("stored-prep", lazy = true) }
    fun close() = client.closeNative()
}
