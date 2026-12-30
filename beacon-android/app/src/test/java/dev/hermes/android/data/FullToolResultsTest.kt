package dev.hermes.android.data

import androidx.compose.runtime.mutableStateOf
import dev.hermes.android.BeaconViewModel
import dev.hermes.android.ChatState
import dev.hermes.android.core.json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/**
 * Row 185: the whole tool results an opened card shows live in one bounded map for the app, by chat scope and stored row, so a
 * rebuilt row, a send or a scroll away keeps them; the newest read stays, the oldest leave, and a sign-out empties it.
 */
class FullToolResultsTest {
    @Test fun aReadTextStaysForItsOwnChatAndRow() {
        val texts = FullToolResults()
        assertNull(texts.get("acct:profile:s1", 41))
        texts.put("acct:profile:s1", 41, "the whole result")
        assertEquals("the whole result", texts.get("acct:profile:s1", 41))
        // Another chat, another account and another row are other results, never this one.
        assertNull(texts.get("acct:profile:s2", 41))
        assertNull(texts.get("acct:profile:s1", 42))
        assertNull(texts.get("other:profile:s1", 41))
    }

    @Test fun aReReadRowReplacesItsTextAndIsNotCountedTwice() {
        val texts = FullToolResults(maxChars = 20)
        texts.put("s", 1, "a".repeat(18))
        texts.put("s", 1, "b")
        assertEquals("b", texts.get("s", 1))
        // The old 18 characters are not still on the books: a second 18 fits beside the replaced one.
        texts.put("s", 2, "c".repeat(18))
        assertEquals("c".repeat(18), texts.get("s", 2))
        assertEquals("b", texts.get("s", 1))
    }

    @Test fun theOldestTextLeavesWhenTheLimitIsReachedAndTheNewestStays() {
        val texts = FullToolResults(maxChars = 10)
        texts.put("s", 1, "a".repeat(6))
        texts.put("s", 2, "b".repeat(6))
        assertNull(texts.get("s", 1))
        assertEquals("b".repeat(6), texts.get("s", 2))
        // The text just read is never what an overflowing limit throws away.
        texts.put("s", 3, "c".repeat(9))
        assertNull(texts.get("s", 2))
        assertEquals("c".repeat(9), texts.get("s", 3))
    }

    @Test fun oneResultOverTheLimitIsNotKeptWhole() {
        val texts = FullToolResults(maxChars = 5)
        texts.put("s", 1, "abcdef")
        assertNull(texts.get("s", 1))
        // It is not kept either, so the limit is the memory the map can hold.
        texts.put("s", 2, "abcde")
        assertEquals("abcde", texts.get("s", 2))
    }

    @Test fun signOutEmptiesEveryChatItKept() {
        val texts = FullToolResults()
        texts.put("s1", 1, "one")
        texts.put("s2", 2, "two")
        texts.clear()
        assertNull(texts.get("s1", 1))
        assertNull(texts.get("s2", 2))
        // What is read after the sign-out still fits.
        texts.put("s1", 1, "again")
        assertEquals("again", texts.get("s1", 1))
    }

    private class Hermes(private val preview: String, private val whole: String, private val session: String = "stored-a") {
        val singleReads = AtomicInteger()
        val row = json(
            "row_id" to 41L, "role" to "tool", "tool_call_id" to "call-1", "tool_name" to "terminal",
            "content" to preview, "content_truncated" to true,
            "content_bytes" to whole.toByteArray().size, "content_chars" to whole.codePointCount(0, whole.length),
        )
        private val wholeRow = json(
            "row_id" to 41L, "role" to "tool", "tool_call_id" to "call-1", "tool_name" to "terminal",
            "content" to whole, "content_bytes" to whole.toByteArray().size, "content_chars" to whole.codePointCount(0, whole.length),
        )
        val client = BeaconClient(
            AuthContext("https://native.example", emptyList(), "owner", "default", backend = "hermes-dashboard"),
            null,
        ) { builder ->
            builder.addInterceptor(Interceptor { chain ->
                val request = chain.request()
                val path = request.url.encodedPath
                val status: Int
                val body: JSONObject
                when {
                    path == CANONICAL_TICKET_PATH -> { status = 404; body = json("detail" to "Not Found") }
                    path == "/api/sessions/$session/messages/41" -> if (singleReads.incrementAndGet() == 1) {
                        status = 200; body = json("session_id" to session, "profile" to "default", "message" to wholeRow)
                    } else {
                        status = 503; body = json("detail" to "Synthetic unavailable")
                    }
                    else -> { status = 404; body = json("detail" to "Not Found") }
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Synthetic")
                    .body(body.toString().toResponseBody("application/json".toMediaType())).build()
            })
        }
    }

    private fun viewModel(client: BeaconClient, sessionId: String = "stored-a", storedSessionId: String = sessionId): BeaconViewModel {
        val unsafe = Class.forName("sun.misc.Unsafe").getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val vm = unsafe.javaClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, BeaconViewModel::class.java) as BeaconViewModel
        val type = BeaconViewModel::class.java
        listOf("clientDrawn", "sourceScopeDrawn", "cachedOwnerDrawn", "newChatDrawn").forEach { type.getDeclaredField(it).apply { isAccessible = true }.set(vm, mutableStateOf(Any())) }
        type.getDeclaredField("client").apply { isAccessible = true }.set(vm, client)
        val chat = ChatState(sessionId = sessionId, raw = json(
            "session_id" to sessionId, "stored_session_id" to storedSessionId, "profile" to "default", "messages" to JSONArray(),
        ))
        type.getDeclaredField("_chat").apply { isAccessible = true }.set(vm, MutableStateFlow(chat))
        type.declaredFields.firstOrNull { it.name == "fullResults" }?.let { field ->
            field.isAccessible = true
            val constructor = (field.type.declaredConstructors.firstOrNull { it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType }
                ?: field.type.declaredConstructors.first { it.parameterCount == 0 }).apply { isAccessible = true }
            field.set(vm, if (constructor.parameterCount == 0) constructor.newInstance() else constructor.newInstance(4_000_000))
        }
        return vm
    }

    @Test fun aRebuiltRowAfterASendUsesTheWholeTextAlreadyRead() = runBlocking {
        val whole = "line one\n" + "z".repeat(3900) + "\nthe end of the result"
        val hermes = Hermes(whole.take(2048), whole)
        try {
            val vm = viewModel(hermes.client)
            assertEquals("the opened card reads its stored row once", whole, vm.fullToolResult(hermes.row))
            assertEquals(1, hermes.singleReads.get())
            // The next message rebuilds every row as a new JSONObject while Hermes is unreachable for a re-read.
            val rebuilt = JSONObject(hermes.row.toString())
            val sent = json("row_id" to 42L, "role" to "user", "content" to "One more synthetic question")
            val chat = ChatState(sessionId = "stored-a", raw = json(
                "session_id" to "stored-a", "stored_session_id" to "stored-a", "profile" to "default",
                "messages" to JSONArray().put(hermes.row).put(sent).put(rebuilt),
            ))
            BeaconViewModel::class.java.getDeclaredField("_chat").apply { isAccessible = true }.set(vm, MutableStateFlow(chat))
            assertEquals("the saved turn keeps the whole result without reading it again", whole, vm.fullToolResult(rebuilt))
            assertEquals("only the first open read the row", 1, hermes.singleReads.get())
        } finally { hermes.client.closeNative() }
    }

    @Test fun aCompressedChatReadsItsWholeRowWhenTheAnswerNamesTheProjectedTip() = runBlocking {
        // The list projects a compression root to its tip; after a resume or pick stored_session_id names the older
        // logical owner while the open chat keeps the projected tip. Hermes' single-row answer keeps the requested tip.
        val whole = "line one\n" + "z".repeat(3900) + "\nthe end of the result"
        val hermes = Hermes(whole.take(2048), whole, session = "chat-tip")
        try {
            val vm = viewModel(hermes.client, sessionId = "chat-tip", storedSessionId = "chat-owner")
            assertEquals("the card reads its whole row for the compressed chat", whole, vm.fullToolResult(hermes.row))
            assertEquals(1, hermes.singleReads.get())
        } finally { hermes.client.closeNative() }
    }
}
