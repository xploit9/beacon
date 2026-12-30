package dev.hermes.android.data

import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.core.Scope
import dev.hermes.android.core.rows
import dev.hermes.android.core.string
import dev.hermes.android.LIVE_TURN
import dev.hermes.android.push.cacheSettledChat
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * chat-live 435 (PLAN 186): a chat whose turn ended while the owner was in another chat or another signed-in profile is written by Hermes' own
 * completion notice, from the newest rows only, merged by row id. A page that does not touch the copy is a gap, and the caller reads the whole chat.
 *
 * The write itself is driven in `dev.hermes.android.ChatCopyOpenTest`, in the owner's own order; this class drives the pieces it is made of.
 */
class ChatCopySyncTest {
    private fun row(id: Long, text: String = "row $id") = JSONObject().put("id", id).put("role", "user").put("content", text)

    private fun copy(ids: LongRange, limit: Int? = null, wrapped: Boolean = false, preview: Boolean = false): JSONObject {
        val body = JSONObject().put("session_id", "chat-x").put("profile", "work")
            .put("messages", JSONArray(ids.map { row(it) })).put("message_count", ids.last)
        if (preview) body.put("_preview_window", true)
        if (limit != null) body.put("history_limit", limit)
        return if (wrapped) JSONObject().put("session", body) else body
    }

    private fun page(ids: LongRange) = JSONObject().put("session_id", "chat-x")
        .put("messages", JSONArray(ids.map { row(it) })).put("message_count", ids.last)

    private fun scope(profile: String, session: String = "") = Scope("https://hermes.example.com", "owner", profile).session(session)

    @Test fun aCompletionInANonCurrentProfileNamesThatChatsRows() {
        val events = listOf(
            JSONObject().put("kind", "completion").put("session_id", "chat-x").put("profile", "work"),
            // A chat changed on another Hermes surface keeps the same refresh, and says nothing about a turn.
            JSONObject().put("kind", "chat_changed").put("session_id", "chat-y").put("profile", "home"),
            // A repeated notice for the same chat is one write, and an approval, a call or a test names no chat copy.
            JSONObject().put("kind", "completion").put("session_id", "chat-x").put("profile", "work"),
            JSONObject().put("kind", "approval").put("session_id", "chat-z").put("profile", "work"),
            JSONObject().put("kind", "test").put("session_id", "").put("profile", "work"),
            JSONObject().put("kind", "completion").put("session_id", "../etc").put("profile", "work"),
            // A schedule's post is a new row in its thread; a turn that runs there goes on.
            JSONObject().put("kind", "task_result").put("session_id", "chat-t").put("profile", "work"),
        )
        assertEquals(
            listOf(ChatCopyTarget("work", "chat-x", ended = true), ChatCopyTarget("home", "chat-y"), ChatCopyTarget("work", "chat-t", first = true)),
            chatCopyTargets(events),
        )
        // A chat changed first and its completion after it: the page still names one chat, and that turn has ended.
        assertEquals(
            listOf(ChatCopyTarget("home", "chat-y", ended = true)),
            chatCopyTargets(listOf(
                JSONObject().put("kind", "chat_changed").put("session_id", "chat-y").put("profile", "home"),
                JSONObject().put("kind", "failure").put("session_id", "chat-y").put("profile", "home"),
            )),
        )
    }

    @Test fun anEndedTurnLeavesNoStreamForTheNextOpenToAttach() {
        val running = copy(1L..3L).put("active_stream_id", "stream-9").put("running", true)
        val ended = endedChatCopy(running)
        assertEquals("", chatCopyBody(ended).string("active_stream_id"))
        assertFalse(chatCopyBody(ended).optBoolean("running"))
        // The rows are the transcript's, and the copy it came from is left as it was.
        assertEquals(listOf(1L, 2L, 3L), chatCopyBody(ended).rows("messages").map { it.getLong("id") })
        assertEquals("stream-9", chatCopyBody(running).string("active_stream_id"))
    }

    @Test fun aFinishedReplyRefreshMergesTheNewestRowsByRowId() {
        val merged = requireNotNull(mergedNewestRows(copy(1L..3L), page(3L..6L)))
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L), merged.rows("messages").map { it.getLong("id") })
        assertEquals(6, merged.optInt("message_count"))
        // The rows the copy already held stay once, whatever the page repeats.
        assertEquals(6, merged.rows("messages").map { it.getLong("id") }.distinct().size)
    }

    @Test fun aPageWithoutTheCopysLastRowIsAGapAndTheCallerReadsTheWholeChat() {
        // Older rows were dropped from the newest window: the page cannot say what belongs between 3 and 5.
        assertNull(mergedNewestRows(copy(1L..3L), page(5L..8L)))
        // A copy with no rows at all has no anchor either.
        assertNull(mergedNewestRows(copy(1L..0L), page(1L..2L)))
        // A page whose rows do not climb is not a transcript page.
        val scrambled = JSONObject().put("messages", JSONArray(listOf(row(1), row(3), row(2))))
        assertNull(mergedNewestRows(copy(1L..1L), scrambled))
    }

    @Test fun rowsDeletedUnderTheCopyAreAGapTooSoTheUndoIsRead() {
        // An undo on another surface: the page's newest row is below the copy's last one, so the copy holds rows Hermes deleted. Merging would keep
        // them and mark a chat current over a transcript nobody has; the answer is the whole chat, which is what the caller then reads.
        assertNull(mergedNewestRows(copy(1L..9L), page(2L..6L)))
        assertNull(mergedNewestRows(copy(1L..9L), page(3L..8L)))
        // The newest row being the copy's own last one is not a deletion: nothing was added and the copy stands.
        assertEquals(9, requireNotNull(mergedNewestRows(copy(1L..9L), page(5L..9L))).rows("messages").size)
    }

    @Test fun aRefreshOfAnUnchangedChatWritesNothingNew() {
        val unchanged = requireNotNull(mergedNewestRows(copy(1L..4L), page(2L..4L)))
        assertEquals(listOf(1L, 2L, 3L, 4L), unchanged.rows("messages").map { it.getLong("id") })
    }

    @Test fun theSuccessfulEmptyNewestPageReplacesTheBubbleCopyWithoutAnotherRead() {
        val empty = JSONObject().put("session_id", "chat-x").put("profile", "work").put("messages", JSONArray())
            .put("pagination", JSONObject().put("limit", CHAT_COPY_ROW_WINDOW).put("offset", 0).put("returned", 0))
        val merged = chatCopyBody(requireNotNull(mergedNewestRows(copy(1L..2L, wrapped = true), empty)))
        assertEquals(0, merged.getJSONArray("messages").length())
        assertEquals(0, merged.getInt("message_count"))
        assertEquals("work", merged.getString("profile"))
    }

    @Test fun aPreviewWindowsCopyThatTheHoldMergedIntoIsStillOnlyAPreview() {
        // The chat list warms an 8-row window for a chat never opened on this phone; a completion merges its rows into it. The rows are kept and the
        // copy still says what it is, so the list's own warm-up replaces it and the chat's open reads the whole transcript.
        val warmed = requireNotNull(mergedNewestRows(copy(1L..8L, preview = true), page(8L..10L)))
        assertEquals((1L..10L).toList(), warmed.rows("messages").map { it.getLong("id") })
        assertTrue(warmed.optBoolean("_preview_window"))
    }

    @Test fun theNewestThirtyRowsBoundTheReadAndTheCopyKeepsItsOwnLimit() {
        assertEquals(30, CHAT_COPY_ROW_WINDOW)
        val window = page(1L..30L)
        val merged = requireNotNull(mergedNewestRows(copy(1L..30L), window))
        assertEquals(30, merged.rows("messages").size)
        // A chat opened at a bounded history keeps that bound rather than growing on every completion.
        val bounded = copy(1L..40L, limit = 20)
        val grown = requireNotNull(mergedNewestRows(bounded, page(38L..44L)))
        assertEquals(20, grown.rows("messages").size)
        assertEquals(44L, grown.rows("messages").last().getLong("id"))
    }

    @Test fun theCopyKeepsTheShapeHermesSentItIn() {
        // A legacy `/api/session` answer wraps the chat; the merge must not drop that wrapper for the open that reads it back.
        val wrapped = requireNotNull(mergedNewestRows(copy(1L..2L, wrapped = true), page(2L..3L)))
        val body = requireNotNull(wrapped.optJSONObject("session"))
        assertEquals(3, body.rows("messages").size)
        assertFalse(wrapped.has("messages"))
    }

    @Test fun aWrittenCopyCarriesNoClaimToBeCurrent() = runBlocking {
        // Nothing is stamped: a copy is a fast first frame, and the write only brings it up to date. The open reads after it either way.
        val store = MapStore()
        val chat = scope("work", "chat-x")
        store.held[chat.key] = copy(1L..3L)
        val written = requireNotNull(writeNewestChatCopy(store, Page(page(3L..5L)), chat, ended = true))
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), written.rows("messages").map { it.getLong("id") })
        assertFalse("no stamp, no claim", written.has("_copy_feed"))
        assertEquals(written.toString(), store.held[chat.key]?.toString())
    }

    /** Hermes with one long chat: its newest rows by the asked limit, and every limit it was asked for. */
    private inner class LongChat(private val rows: List<JSONObject>) {
        val limits = java.util.concurrent.CopyOnWriteArrayList<Int>()
        val client = BeaconClient(AuthContext("https://hermes.example.com", emptyList(), "owner", "work", backend = "hermes-dashboard"), null) { builder ->
            builder.addInterceptor(Interceptor { chain ->
                val url = chain.request().url
                val body = when (url.encodedPath) {
                    "/api/sessions/chat-x" -> JSONObject().put("id", "chat-x").put("profile", "work").put("message_count", rows.size)
                    "/api/sessions/chat-x/messages" -> {
                        val limit = url.queryParameter("limit").orEmpty().toInt().also(limits::add)
                        JSONObject().put("session_id", "chat-x").put("profile", "work").put("messages", JSONArray(rows.takeLast(limit)))
                    }
                    else -> null
                }
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(if (body == null) 404 else 200).message("Synthetic")
                    .body((body ?: JSONObject().put("detail", "Not Found")).toString().toResponseBody("application/json".toMediaType())).build()
            })
        }
    }

    /** One reply of the chat ends with Keep connected on: what Hermes was asked for, and the rows the phone then holds. */
    private fun settled(hermesRows: LongRange, held: JSONObject?): Pair<List<Int>, List<Long>> = runBlocking {
        val phone = InMemoryProjectionCache()
        val chat = scope("work", "chat-x")
        held?.let { phone.cache.writeSession(chat, it.toString()) }
        val hermes = LongChat(hermesRows.map { row(it) })
        try { cacheSettledChat(phone.cache, hermes.client, scope("work"), "chat-x") } finally { hermes.client.closeNative() }
        val saved = chatCopyBody(JSONObject(requireNotNull(phone.read(chat, "session"))))
        hermes.limits.toList() to saved.rows("messages").map { it.getLong("id") }
    }

    @Test fun withKeepConnectedAFinishedReplyReadsOnlyTheNewestRows() {
        val (asked, rows) = settled(1L..402L, copy(1L..400L, limit = 500))
        assertEquals("one small read, not the whole chat", listOf(CHAT_COPY_ROW_WINDOW), asked)
        assertEquals((1L..402L).toList(), rows)
    }

    @Test fun aReplyThatEndsWhileTheNextTurnRunsKeepsThatTurn() = runBlocking<Unit> {
        fun reply(id: Long) = row(id).put("role", "assistant")
        fun mine(id: Long, submission: String) = row(id).put("display_metadata", JSONObject().put("submission_id", submission))
        val first = listOf(mine(1, "sub-1"), reply(2))
        val second = mine(3, "sub-2")
        val record = JSONObject().put("stream_id", "runtime-1").put("submission_id", "sub-2").toString()
        val chat = scope("work", "chat-x")
        /** Turn 1's completion is read when Hermes holds [rows]: the claim, the record and the row count the phone then has. */
        suspend fun after(rows: List<JSONObject>): Triple<String, String?, Int> {
            val phone = InMemoryProjectionCache()
            phone.cache.writeSession(chat, copy(1L..1L).put("active_stream_id", "runtime-1").put("running", true).toString())
            phone.cache.write(chat, LIVE_TURN, record)
            val hermes = LongChat(rows)
            try { cacheSettledChat(phone.cache, hermes.client, scope("work"), "chat-x") } finally { hermes.client.closeNative() }
            val saved = JSONObject(requireNotNull(phone.read(chat, "session")))
            return Triple(saved.string("active_stream_id"), phone.read(chat, LIVE_TURN), saved.rows("messages").size)
        }
        assertEquals("turn 2 runs: its claim and its record stay, and turn 1's reply is there", Triple("runtime-1", record, 3), after(first + second))
        assertEquals("turn 2 has started and its row is not saved yet", Triple("runtime-1", record, 2), after(first))
        assertEquals("turn 2 has ended too", Triple("", null, 4), after(first + second + reply(4)))
    }

    @Test fun withKeepConnectedAGapAFirstCopyAndAListPreviewReadTheWholeChat() {
        assertEquals("the page does not touch the copy", listOf(CHAT_COPY_ROW_WINDOW, 500) to (1L..402L).toList(), settled(1L..402L, copy(1L..300L, limit = 500)))
        assertEquals("a chat never opened here is saved for its first open", listOf(500) to (1L..402L).toList(), settled(1L..402L, null))
        assertEquals("the list's preview is not a chat", listOf(500) to (1L..402L).toList(), settled(1L..402L, copy(395L..400L, preview = true)))
    }

    @Test fun aWinningRewindRetiresOnlyItsSavedAttemptAndAStaleRewindRetiresNothing() = runBlocking {
        val phone = InMemoryProjectionCache()
        val chat = scope("work", "chat-x")
        val sent = QueuedMessage("Saved", state = "settled", outcome = "completed", rowId = "1")
        val held = QueuedMessage("Held", state = "queued", held = "stop", rowId = "2")
        val wrong = QueuedMessage("Unproved attempt", state = "sent", rowId = "3")
        phone.cache.writeSession(chat, copy(1L..3L).apply {
            getJSONArray("messages").getJSONObject(2).put("display_metadata", JSONObject().put("submission_id", "another-send"))
        }.toString())
        val draft = Draft(text = "Keep typing", queued = listOf(sent, held, wrong))
        phone.cache.changeBox(chat) { draft }
        val emptied = page(1L..0L)
        val store = chatCopyStore(phone.cache)
        val prior = checkNotNull(store.held(chat))
        phone.cache.writeSession(chat, copy(1L..4L).toString())
        assertFalse(store.write(chat, checkNotNull(mergedNewestRows(prior, emptied)), prior))
        assertEquals(draft, Draft.decodeStored(checkNotNull(phone.read(chat, "draft"))))
        phone.cache.writeSession(chat, prior.toString())
        assertTrue(store.write(chat, checkNotNull(mergedNewestRows(prior, emptied)), prior))
        val saved = Draft.decodeStored(checkNotNull(phone.read(chat, "draft")))
        assertEquals("Keep typing", saved.text)
        assertEquals(listOf(held, wrong), saved.queued)
    }

    @Test fun aBackgroundCopyReadBeforeTheEndCannotPutTheNameBack() = runBlocking {
        val phone = InMemoryProjectionCache()
        val chat = scope("work", "chat-x")
        val ended = copy(1L..3L)
        phone.cache.writeSession(chat, copy(1L..2L).put("_display_submission_id", "ended").toString())
        val source = object : ChatCopySource {
            override suspend fun newestRows(): JSONObject {
                phone.cache.writeSession(chat, ended.toString())
                return page(2L..3L)
            }
            override suspend fun wholeChat(): JSONObject? = null
        }
        assertNull("a refused write cannot be painted", writeNewestChatCopy(chatCopyStore(phone.cache), source, chat, ended = false))
        assertEquals(ended.toString(), phone.read(chat, "session"))
    }

    /** Two notices of one chat a moment apart: the first one's answer comes last and must not take the newer post away again. */
    @Test fun anAnswerThatComesLateDoesNotReplaceANewerOne() = runBlocking {
        val store = MapStore()
        val chat = scope("work", "chat-x")
        store.held[chat.key] = copy(1L..3L)
        val late = kotlinx.coroutines.CompletableDeferred<Unit>()
        val slow = object : ChatCopySource {
            override suspend fun newestRows(): JSONObject { late.await(); return page(3L..4L) }
            override suspend fun wholeChat(): JSONObject? = null
        }
        val first = launch(kotlinx.coroutines.Dispatchers.Unconfined) { writeNewestChatCopy(store, slow, chat, ended = false) }
        val second = launch(kotlinx.coroutines.Dispatchers.Unconfined) { writeNewestChatCopy(store, Page(page(3L..5L)), chat, ended = false) }
        late.complete(Unit)
        first.join(); second.join()
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), store.held.getValue(chat.key).rows("messages").map { it.getLong("id") })
    }

    private class MapStore : ChatCopyStore {
        val held = mutableMapOf<String, JSONObject>()
        override suspend fun held(scope: Scope): JSONObject? = held[scope.key]
        override suspend fun write(scope: Scope, copy: JSONObject, prior: JSONObject?): Boolean {
            held[scope.key] = copy
            return true
        }
    }

    private class Page(private val newest: JSONObject?) : ChatCopySource {
        override suspend fun newestRows(): JSONObject? = newest
        override suspend fun wholeChat(): JSONObject? = null
    }
}
