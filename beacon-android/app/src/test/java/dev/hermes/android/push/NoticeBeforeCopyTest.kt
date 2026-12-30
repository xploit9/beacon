package dev.hermes.android.push

import dev.hermes.android.core.Scope
import dev.hermes.android.core.rows
import dev.hermes.android.data.ChatCopySource
import dev.hermes.android.data.ChatCopyStore
import dev.hermes.android.data.writeNewestChatCopy
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureTimeMillis

/**
 * chat-live 435, Root's re-review of 55ca1a91, finding 8: a finished turn's push read and wrote the chat's copy before it posted the alert, inside the
 * notice's one twenty-second budget. A whole-chat answer for a big chat on the owner's 5G link could use all of it, and the timeout is a cancellation, so the
 * reply's text and its Reply action never posted at all. The text posts first now, and the copy is written after it under a budget of its own.
 *
 * The view model and the job cannot be built in this project (no Robolectric: `theFirstFrameReadsTheScopeThatSignedIn` in `data/AccountCacheBoundaryTest`
 * records that), so the order is a function the job takes and the tests drive it with the real copy write behind a slow link.
 */
class NoticeBeforeCopyTest {
    /** The copy this phone holds, and the one it is given: the projection cache's two operations. */
    private class Copies(private val prior: JSONObject) : ChatCopyStore {
        var written: JSONObject? = null
        override suspend fun held(scope: Scope): JSONObject? = prior
        override suspend fun write(scope: Scope, copy: JSONObject, prior: JSONObject?): Boolean {
            written = copy
            return true
        }
    }

    /** Hermes' two answers for one chat on a link that takes [readMillis] per request, in the order the notice asked for them. */
    private class Hermes(
        private val newest: JSONObject?,
        private val whole: JSONObject? = null,
        private val readMillis: Long = 0,
        val order: MutableList<String> = mutableListOf(),
    ) : ChatCopySource {
        var asked = false
            private set

        override suspend fun newestRows(): JSONObject? {
            order += "the newest rows"
            asked = true
            delay(readMillis)
            return newest
        }

        override suspend fun wholeChat(): JSONObject? {
            order += "the whole chat"
            delay(readMillis)
            return whole
        }
    }

    private fun scope(profile: String, session: String = "") = Scope("https://hermes.example.com", "owner", profile).session(session)

    private fun row(id: Long) = JSONObject().put("id", id).put("role", "user").put("content", "row $id")

    private fun page(ids: LongRange) = JSONObject().put("session_id", "chat-x").put("profile", "work")
        .put("messages", JSONArray(ids.map(::row))).put("message_count", ids.last)

    private fun runningPage(ids: LongRange, stream: String) = page(ids).put("active_stream_id", stream).put("running", true)

    @Test fun aSlowWholeChatReadStillLeavesTheReplyTextAndItsReplyActionPosted() = runBlocking {
        val copies = Copies(page(1L..3L))
        val order = mutableListOf<String>()
        // The page cannot be placed against the copy, so Hermes is asked for the whole chat, and on this link that never answers in time.
        val slowLink = Hermes(newest = null, whole = page(1L..9L), readMillis = 30_000, order = order)
        val spent = measureTimeMillis {
            noticeTextThenChatCopy(budgetMillis = 100, postText = {
                // Hermes' words, the tap target and the Reply action, as the notice posts them.
                order += "the reply's text"
            }, writeCopy = {
                writeNewestChatCopy(copies, slowLink, scope("work", "chat-x"), ended = true)
            })
        }
        // The words came first and the alert was never waiting on the chat: the read runs behind it, and only its own budget is spent on the read.
        assertEquals(listOf("the reply's text", "the newest rows"), order)
        assertTrue("the chat's copy was read", slowLink.asked)
        assertTrue("the notice waited $spent ms for the chat's copy", spent < 5_000)
        assertNull("the read was cut before it could write the copy", copies.written)
    }

    @Test fun aNoticeThatFinishesWithoutPostingStillWritesTheChatsCopy() = runBlocking {
        // The route can come back with no preview, or the posted alert can be gone by the time its text is ready: nothing posts, and the chat's copy is
        // still brought up to date, because that decision was taken while the route was in hand.
        val copies = Copies(runningPage(1L..3L, stream = "stream-9"))
        val order = mutableListOf<String>()
        val hermes = Hermes(newest = page(3L..5L), order = order)
        noticeTextThenChatCopy(budgetMillis = 5_000, postText = {
            order += "nothing to post"
        }, writeCopy = {
            order += "the chat's copy"
            writeNewestChatCopy(copies, hermes, scope("work", "chat-x"), ended = true)
        })
        assertEquals(listOf("nothing to post", "the chat's copy", "the newest rows"), order)
        val written = requireNotNull(copies.written)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), written.rows("messages").map { it.getLong("id") })
        // The notice said the turn ended, so the copy names no stream for the next open to attach.
        assertEquals("", written.optString("active_stream_id"))
        assertFalse(written.optBoolean("running"))
    }
}
