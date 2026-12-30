package dev.hermes.android.push

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 182: the poll answer carries the reply's own words, so the alert it posts is final on that link and asks Hermes for nothing more. An
 * answer without them (an older plugin, a notice that has no reply) still reads the detail route as before.
 */
class PollPreviewTest {
    @Test fun aPolledJobEndCarriesItsStoredChatEvenWithoutPreviewWords() {
        val data = keepConnectedPushData(event(carried = false).put("kind", "activity_end")
            .put("activity_ref", "bg-job").put("conversation_ref", "delivery-1").put("session_id", "chat-1"))
        assertEquals("chat-1", data["session_id"])
        assertEquals("delivery-1", data["conversation_ref"])
    }

    private fun event(carried: Boolean): JSONObject {
        val event = JSONObject().put("kind", "completion").put("event_id", "event-1").put("source_ref", "source-1")
            .put("conversation_ref", "chat-1").put("session_id", "chat-1").put("state", "pending").put("expires_at", 1_700_000_000)
            .put("created", 1_700_000_000.75).put("title", "Reply ready").put("body", "A reply is ready.")
        if (carried) event.put("preview", JSONObject().put("title", "Deploy notes").put("body", "Done. The build is green."))
        return event
    }

    @Test fun thePollsWordsPaintTheAlertWithoutADetailRead() {
        val route = requireNotNull(pollPreviewRoute(event(carried = true), "owner", "default"))

        val preview = requireNotNull(route.optJSONObject("preview"))
        assertEquals("Deploy notes", preview.optString("title"))
        assertEquals("Done. The build is green.", preview.optString("body"))
        // The same route shape the detail read returns, so the alert's own rules (title, quiet, reply action) apply unchanged.
        assertEquals("event-1", route.optString("event_id"))
        assertEquals("source-1", route.optString("source_ref"))
        assertEquals("owner", route.optString("owner_id"))
        assertEquals("default", route.optString("profile"))
        assertEquals("chat-1", route.optString("conversation_ref"))
        assertEquals("chat-1", route.optString("session_id"))
        assertEquals("completion", route.optString("kind"))
        assertEquals("the turn's own creation time rides the carried route", "1700000000", route.optString("created_at"))
        assertTrue(previewReadNeeded("completion", showMessageText = true, carried = true).not())
    }

    @Test fun anAnswerWithoutTheWordsStillReadsTheDetailRoute() {
        assertNull("the generic line is not words", pollPreviewRoute(event(carried = false), "owner", "default"))
        assertTrue(previewReadNeeded("completion", showMessageText = true, carried = false))
        // 274 still rules: with message text off, nothing is read however the words arrived.
        assertFalse(previewReadNeeded("completion", showMessageText = false, carried = false))
        assertFalse(previewReadNeeded("completion", showMessageText = false, carried = true))
    }

    @Test fun genericPreviewPairsStillReadTheDetailRoute() {
        val generic = listOf(
            Triple("completion", "Reply ready", "A reply is ready."),
            Triple("failure", "Beacon work failed", "Open Beacon to see what went wrong."),
            Triple("approval", "Approval needed", "Open Beacon to review the request."),
            Triple("clarify", "Question for you", "Open Beacon to answer."),
            Triple("task_result", "Task finished", "A task finished."),
        )
        for ((kind, title, body) in generic) {
            val pair = JSONObject().put("title", title).put("body", body)
            val carried = event(carried = false).put("kind", kind).put("title", title).put("body", body).put("preview", pair)
            assertNull("$kind generic pair is not carried words", pollPreviewRoute(carried, "owner", "default"))
        }
    }

    @Test fun onlyACarriedCompletionSkipsTheDetailRead() {
        assertFalse(previewReadNeeded("completion", showMessageText = true, carried = true))
        for (kind in listOf("approval", "clarify", "failure", "task_result")) {
            assertTrue("$kind still reads its detail", previewReadNeeded(kind, showMessageText = true, carried = true))
        }
        assertTrue(previewReadNeeded("working", showMessageText = true, carried = true, phoneSend = true))
        assertTrue(previewReadNeeded("activity_end", showMessageText = true, carried = true))
        assertTrue(previewReadNeeded("agent_phone_task_done", showMessageText = true, carried = true))
    }

    @Test fun aBlankTitleOrBodyIsNotWords() {
        val blankBody = event(carried = true).put("preview", JSONObject().put("title", "Deploy notes").put("body", "  "))
        val blankTitle = event(carried = true).put("preview", JSONObject().put("title", "").put("body", "Done."))
        assertNull(pollPreviewRoute(blankBody, "owner", "default"))
        assertNull(pollPreviewRoute(blankTitle, "owner", "default"))
    }

    /** With message text off the alert shows no words, but it must still know its chat to leave the shade once that chat is read. */
    @Test fun withMessageTextOffAReplyIsRoutedToItsChatWithoutAnyWords() {
        val route = requireNotNull(pollPreviewRoute(event(carried = false), "owner", "default", showMessageText = false))
        assertEquals("chat-1", route.getString("session_id"))
        assertEquals("completion", route.getString("kind"))
        assertNull("every other kind still needs words", pollPreviewRoute(event(carried = false).put("kind", "failure"), "owner", "default", showMessageText = false))
    }

    /** 181 and 308 keep their meaning: a row that posts nothing asks for no preview of any kind. */
    @Test fun aRowThatPostsNothingIsNeverPainted() {
        assertFalse(previewReadNeeded("chat_changed", showMessageText = true, carried = true))
    }

    /** A turn notice reads only for its own screen state, and a working notice only while this phone holds a send (308). */
    @Test fun workingAndEndingNoticesReadOnlyForTheirScreenState() {
        assertFalse(previewReadNeeded("working", showMessageText = true, carried = true))
        assertTrue(previewReadNeeded("working", showMessageText = false, carried = true, phoneSend = true))
        assertTrue(previewReadNeeded("working", showMessageText = true, carried = true, activity = "bg-job"))
        assertFalse(previewReadNeeded("working", showMessageText = false, carried = true, activity = "bg-job"))
        assertTrue(previewReadNeeded("activity_end", showMessageText = false, carried = true))
    }

    /** The plugin says with the notice whether its chat is private, so nothing is asked a second time. */
    @Test fun onlyANoticeOfAChatThatIsNotPrivateNamesItToAndroid() {
        fun named(word: Any?, session: String = "chat", known: Set<String> = emptySet()) =
            noticeNamesChat(JSONObject().put("session_id", session).apply { if (word != null) put("private", word) }, known)
        assertEquals("an ordinary chat", true, named(false))
        assertEquals("a private one of the other phone", false, named(true))
        assertEquals("Hermes' store could not tell", false, named(JSONObject.NULL))
        assertEquals("a plugin too old to say it", true, named(null))
        assertEquals("one this phone knows", false, named(false, known = setOf("chat")))
        assertEquals("a notice of no chat", false, named(false, session = ""))
    }
}
