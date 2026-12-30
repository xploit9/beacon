package dev.hermes.android.push

import dev.hermes.android.Message
import dev.hermes.android.UNCONFIRMED_OUTCOME
import dev.hermes.android.core.Scope
import dev.hermes.android.core.Draft
import dev.hermes.android.core.QueuedMessage
import dev.hermes.android.localCopies
import dev.hermes.android.outboxHead
import dev.hermes.android.data.InMemoryProjectionCache
import dev.hermes.android.notSent
import dev.hermes.android.nextOutboxToSend
import dev.hermes.android.core.json
import dev.hermes.android.data.NativeTurnNotSent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException

/** Synthetic ids only. Reply from the notification (4 Nov): what may be answered, to which chat, and what the notice may claim afterwards. */
class NotificationReplyTest {
    private val scope = Scope("https://hermes.example.com", "owner-1", "work", nativeProvider = "fixture")

    @Test fun recoveredReplyOutcomesReleaseTheNextMessage() {
        val reply = QueuedMessage("typed in the shade", id = "reply-one", state = "unknown")
        val next = QueuedMessage("next message", id = "reply-two")
        val box = Draft(text = "composer", queued = listOf(reply, next))
        assertTrue(requireNotNull(finishNotificationReply(box, reply.id, ReplyState.Sent)).queued == listOf(next))
        val notSent = requireNotNull(finishNotificationReply(box, reply.id, ReplyState.NotSent)).queued.first()
        assertEquals("settled", notSent.state)
        assertEquals("cancelled", notSent.outcome)
        val saved = requireNotNull(finishNotificationReply(box, reply.id, ReplyState.Unsure, "7"))
        assertEquals(next, outboxHead(saved))
        assertEquals("settled", saved.queued.first().state)
        assertEquals(UNCONFIRMED_OUTCOME, saved.queued.first().outcome)
        assertEquals("7", saved.queued.first().afterRowId)
        assertEquals(box.text, saved.text)
        val cutOff = requireNotNull(finishNotificationReply(Draft(queued = listOf(reply)), reply.id, ReplyState.Unsure, "8")).queued.single()
        assertEquals("settled", cutOff.state)
        assertEquals(UNCONFIRMED_OUTCOME, cutOff.outcome)
        assertEquals("8", cutOff.afterRowId)
    }

    @Test fun aSavedReplyReplacesTheUncertainCopyInChatHistory() {
        val reply = QueuedMessage("typed in the shade", id = "reply-one", state = "unknown")
        val saved = requireNotNull(finishNotificationReply(Draft(queued = listOf(reply)), reply.id, ReplyState.Unsure, "7"))
        val history = Message("reply-one", "user", "typed in the shade", submissions = listOf("reply-one"))
        assertTrue(localCopies(listOf(history), saved.queued).isEmpty())
    }

    @Test fun cachedChatBoundarySkipsHiddenRows() {
        val raw = json("messages" to JSONArray().put(
            json("id" to "8", "role" to "assistant", "text" to "hidden", "display_kind" to "hidden"),
        ).put(
            json("id" to "7", "role" to "user", "text" to "visible"),
        )).toString()
        assertEquals("7", notificationReplyBoundary(raw, scope))
        assertNull(notificationReplyBoundary(null, scope))
    }

    @Test fun scheduledActionsSwapReplyForRetryAndBackWhenOutboxIsCleared() {
        assertEquals(listOf(ScheduleAction.REPLY, ScheduleAction.OPEN_THREAD, ScheduleAction.RUN_AGAIN), scheduledActionOrder(hasRetry = false))
        val failed = addNotificationReply(Draft(), "kept text", "reply-one")
        assertEquals(listOf(ScheduleAction.RETRY, ScheduleAction.OPEN_THREAD, ScheduleAction.RUN_AGAIN), scheduledActionOrder(failed.queued.any { it.notSent() }))
        val cleared = failed.copy(queued = emptyList())
        assertEquals(listOf(ScheduleAction.REPLY, ScheduleAction.OPEN_THREAD, ScheduleAction.RUN_AGAIN), scheduledActionOrder(cleared.queued.any { it.notSent() }))
    }

    @Test fun scheduleActionsAcceptOnlyNativeOpaqueJobIds() {
        assertTrue(scheduleJobId("schedule-123_abc"))
        assertFalse(scheduleJobId(""))
        assertFalse(scheduleJobId("../another-profile"))
        assertFalse(scheduleJobId("job?profile=other"))
        assertFalse(scheduleJobId("a".repeat(161)))
    }

    @Test fun failedInlineReplySurvivesAReplacementGenericNoticeInItsChatOutbox() = kotlinx.coroutines.runBlocking {
        val chat = scope.session("chat-one")
        val phone = InMemoryProjectionCache()
        phone.write(chat, "draft", addNotificationReply(null, "remember this", "reply-one").encode(), protected = true)
        assertFalse(previewReadWanted("completion", showMessageText = false))
        assertEquals(pushNoticeTag("source-one", "event-one", "conversation-one", "completion"),
            pushNoticeTag("source-one", "event-two", "conversation-one", "completion"))
        val saved = Draft.decodeStored(requireNotNull(phone.read(chat, "draft")))
        assertEquals("remember this", saved.queued.single().text)
        assertTrue(saved.queued.single().notSent())
        assertNull(nextOutboxToSend(saved))
        assertNull(phone.read(scope.session("other-chat"), "draft"))
    }

    @Test fun failedInlineReplyKeepsAnExistingComposerDraft() {
        val saved = addNotificationReply(Draft(text = "existing words"), "new reply", "reply-one")
        assertEquals("existing words", saved.text)
        assertEquals("new reply", saved.queued.single().text)
        assertTrue(saved.queued.single().notSent())
    }

    @Test fun chatNotificationsShareOnlyTheirOwnSourceAndConversation() {
        val one = pushNoticeTag("source-one", "event-one", "chat-one", "completion")
        assertEquals(one, pushNoticeTag("source-one", "event-two", "chat-one", "task_result"))
        assertTrue(one != pushNoticeTag("source-one", "event-one", "chat-two", "completion"))
        assertTrue(one != pushNoticeTag("source-two", "event-one", "chat-one", "completion"))
        assertTrue(pushNoticeTag("source-one", "event-one", "chat-one", "approval") != pushNoticeTag("source-one", "event-two", "chat-one", "approval"))
    }
    private fun route(kind: String = "completion", session: String = "20261104_090000_abc123", conversation: String = "conv-ref-1", profile: String = "work", owner: String = "owner-1", source: String = "source-ref-1", event: String = "event-1") =
        json("kind" to kind, "session_id" to session, "conversation_ref" to conversation, "profile" to profile, "owner_id" to owner, "source_ref" to source, "event_id" to event)

    @Test fun aChatReplyAndAPostThatLandedInAChatCanBeAnswered() {
        assertTrue(noticeAcceptsReply(route("completion")))
        assertTrue(noticeAcceptsReply(route("task_result")))
    }

    @Test fun nothingElseOffersReply() {
        for (kind in listOf("approval", "clarify", "failure", "working", "test", "incoming_call", "activity_end", "")) assertFalse(kind, noticeAcceptsReply(route(kind)))
        assertFalse("no chat named", noticeAcceptsReply(route(session = "")))
        assertFalse("a chat id that is not an opaque id", noticeAcceptsReply(route(session = "../other/chat")))
        assertFalse("no conversation reference", noticeAcceptsReply(route(conversation = "")))
    }

    @Test fun theTypedTextIsTrimmedAndNeverEmptyOrOverTheAppsLimit() {
        assertEquals("on my way", cleanReply("  on my way \n"))
        assertEquals("two\nlines", cleanReply("two\nlines"))
        assertNull(cleanReply(null))
        assertNull(cleanReply("   \n\t "))
        // Control characters are dropped, line breaks and tabs stay.
        assertEquals("ab", cleanReply("a\u0007b"))
        assertEquals("a\tb", cleanReply("a\tb"))
        assertEquals(REPLY_TEXT_LIMIT, cleanReply("x".repeat(REPLY_TEXT_LIMIT))?.length)
        assertNull(cleanReply("x".repeat(REPLY_TEXT_LIMIT + 1)))
    }

    @Test fun theChatIsTheOneHermesNamesForThisNoticeOfThisOwnerAndProfile() {
        assertEquals("20261104_090000_abc123", replySession(route(), "source-ref-1", "event-1", scope))
        assertEquals("a task post lands in its chat too", "20261104_090000_abc123", replySession(route("task_result"), "source-ref-1", "event-1", scope))
    }

    @Test fun aRouteOfAnotherNoticeOwnerProfileOrKindNamesNoChat() {
        assertNull("another source", replySession(route(source = "source-ref-2"), "source-ref-1", "event-1", scope))
        assertNull("another event", replySession(route(event = "event-2"), "source-ref-1", "event-1", scope))
        assertNull("another owner", replySession(route(owner = "owner-2"), "source-ref-1", "event-1", scope))
        assertNull("another profile", replySession(route(profile = "home"), "source-ref-1", "event-1", scope))
        assertNull("a question is answered in its own card, not by reply", replySession(route("clarify"), "source-ref-1", "event-1", scope))
        assertNull("no chat", replySession(route(session = ""), "source-ref-1", "event-1", scope))
        assertNull("an unsafe chat id", replySession(route(session = "a/b"), "source-ref-1", "event-1", scope))
    }

    @Test fun theMessageIsStartedInTheSameWayTheComposerStartsIt() {
        val body = replyStartBody("chat-1", "on my way", "work", "request-1")
        assertEquals("chat-1", body.getString("session_id"))
        assertEquals("on my way", body.getString("message"))
        assertEquals("work", body.getString("profile"))
        assertEquals("request-1", body.getString("client_request_id"))
        assertEquals(0, body.getJSONArray("attachments").length())
        // No model pick: the chat keeps the model it has.
        assertFalse(body.has("model")); assertFalse(body.has("model_provider"))
    }

    @Test fun onlyAnAcceptedStartIsSent() {
        assertEquals(ReplyState.Sent, replyOutcome(JSONObject().put("accepted", true).put("status", "started")))
        assertEquals(ReplyState.Sent, replyOutcome(JSONObject().put("accepted", true).put("status", "queued")))
        assertEquals(ReplyState.Unsure, replyOutcome(JSONObject().put("accepted", false).put("status", "unknown")))
        assertEquals(ReplyState.Unsure, replyOutcome(JSONObject()))
    }

    @Test fun aFailureThatCannotHaveSentMayBeRetriedAndALateOneMustNotBe() {
        assertEquals("before the hand-over", ReplyState.NotSent, replyOutcomeFor(IOException("boom"), attempted = false))
        assertEquals(ReplyState.NotSent, replyOutcomeFor(NativeTurnNotSent("Couldn't open the chat. Your message is kept."), attempted = true))
        assertEquals("never connected", ReplyState.NotSent, replyOutcomeFor(ConnectException("refused"), attempted = true))
        assertEquals(ReplyState.NotSent, replyOutcomeFor(SocketTimeoutException("connect timed out"), attempted = true))
        assertEquals("a lost answer after the hand-over", ReplyState.Unsure, replyOutcomeFor(IOException("stream closed"), attempted = true))
        assertEquals(ReplyState.Unsure, replyOutcomeFor(SocketTimeoutException("timeout"), attempted = true))
    }

    @Test fun aSecondPreviewRefreshDoesNotAddAnotherReply() {
        assertFalse(carriesReply(emptyList()))
        assertFalse(carriesReply(listOf(null, "answer")))
        assertTrue(carriesReply(listOf("answer", REPLY_KEY)))
    }

    @Test fun theAnswerReplacesTheSentNoticeOfItsOwnChatOnly() {
        val shown = listOf(
            ShownNotice("sent-here", 1, "conv-ref-1", replySent = true),
            ShownNotice("sent-elsewhere", 1, "conv-ref-2", replySent = true),
            ShownNotice("plain-here", 1, "conv-ref-1", replySent = false),
            ShownNotice("sent-here-call", 2, "conv-ref-1", replySent = true),
            ShownNotice("new", 1, "conv-ref-1", replySent = true),
        )
        assertEquals(listOf("sent-here"), supersededByAnswer(shown, "conv-ref-1", "new").map { it.tag })
        assertTrue("an invalid reference retires nothing", supersededByAnswer(shown, "../x", "new").isEmpty())
        assertTrue(supersededByAnswer(shown, "", "new").isEmpty())
    }

    @Test fun aChatThatIsReadTakesItsRepliesAndFinishedJobs() {
        val shown = listOf(
            ShownNotice("read", 1, "conv-ref-1", replySent = false, chat = "chat-key-1"),
            ShownNotice("another-chat", 1, "conv-ref-2", replySent = false, chat = "chat-key-2"),
            ShownNotice("not-named-yet", 1, "conv-ref-3", replySent = false),
            ShownNotice("a-call", 2, "conv-ref-1", replySent = false, chat = "chat-key-1"),
            ShownNotice("finished-job", 3, "", replySent = false, chat = "chat-key-1"),
            ShownNotice("open-bubble", 1, "conv-ref-4", replySent = false, chat = "chat-key-1", bubble = true),
        )
        assertEquals(listOf("read", "finished-job"), readInChat(shown, "chat-key-1").map { it.tag })
    }

    @Test fun everyReplyLineIsAWrittenSentence() {
        assertEquals(ReplyStrings.all.size, ReplyStrings.all.toSet().size)
        assertTrue(ReplyStrings.all.all { it.isNotBlank() && it == it.trim() })
        // The two outcomes the owner reads, word for word.
        assertEquals("Sent", ReplyStrings.SENT)
        assertEquals("Couldn't send. Open Beacon to try again.", ReplyStrings.NOT_SENT)
        assertNotNull(ReplyStrings.SENDING)
    }
}
