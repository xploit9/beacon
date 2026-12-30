package dev.hermes.android.ui

import dev.hermes.android.Message
import dev.hermes.android.askAgainBody
import dev.hermes.android.core.Draft
import dev.hermes.android.core.PendingSend
import dev.hermes.android.core.Scope
import dev.hermes.android.core.json
import org.json.JSONArray
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure state and payload rules for CHAT batch 1 (rows 42, 95, 96, 100). */
class ChatB1StateTest {
    private val scope = Scope("https://example.com", "synthetic-owner", "default", session = "chat-a")

    @Test fun hiddenLineCountTracksNonblankLinesOnly() {
        assertEquals(0, liveReplyLineCount(""))
        assertEquals(2, liveReplyLineCount("first\n\nsecond\n  \n"))
        assertEquals(3, liveReplyLineCount("one\n\ntwo\nthree"))
    }

    @Test fun liveReplyLineCountIncludesSealedSegments() {
        assertEquals(3, liveReplyLineCount("next", listOf("one\n\ntwo\n  \n")))
        assertEquals(2, liveReplyLineCount("", listOf("sealed one\nsealed two")))
        assertEquals(0, liveReplyLineCount("", listOf("", "  \n")))
    }

    /** Row 42: the words stand only while a waiting card of this chat is drawn and none of it is on the screen. */
    @Test fun needsYouOnlyWhileTheWaitingCardIsOffTheScreen() {
        val cards = listOf("approval:p-1", "clarify:q-1")
        assertTrue("both cards below the screen", waitingCardBelow(cards) { it == "live" || it == "message-1" })
        assertFalse("any part of a card on the screen takes the words away", waitingCardBelow(cards) { it == "clarify:q-1" })
        assertFalse("a chat that waits on nothing says nothing", waitingCardBelow(emptyList()) { false })
    }

    /** Row 42: the way to a card goes to its first line, found from the rows under it rather than by laying the end out. */
    @Test fun waitingCardIndexCountsTheOneLineUnderTheCards() {
        // Twelve messages and the live reply above one card, nothing under it.
        assertEquals(13, waitingCardIndex(14, 1, false))
        // A status line under the card takes the last index: the card's own first line is one before it.
        assertEquals(13, waitingCardIndex(15, 1, true))
        // Approval and question together, one line under them: the first card is the way in, not the second.
        assertEquals(13, waitingCardIndex(16, 2, true))
        // A chat whose rows are not laid out yet still answers an index the list can take.
        assertEquals(0, waitingCardIndex(0, 1, true))
    }

    @Test fun unreadAnchorUsesGlanceSeenWatermarkAndBaseline() {
        val seen = 1_700_000_100_000L
        val glance = ChatGlance(seen = seen, preview = "Earlier line", role = "assistant", at = seen)
        assertEquals(seen, chatSeenThrough(glance, seen - 60_000L, null))
        assertEquals(seen - 60_000L, chatSeenThrough(ChatGlance(), seen - 60_000L, null))
        val messages = listOf(
            Message("read", "user", "Read line", sessionId = scope.session, recordedAt = seen - 1_000L),
            Message("new-1", "assistant", "New line", sessionId = scope.session, recordedAt = seen + 1_000L),
            Message("new-2", "user", "Newer line", sessionId = scope.session, recordedAt = seen + 2_000L),
        )
        val rows = messages.map { RenderedUnreadRow(it.id, listOf(it)) }
        assertEquals("new-1", firstUnreadRowKey(rows, unread = true, seenThrough = chatSeenThrough(glance, 0L, null)))
        assertNull("a chat the list does not mark unread opens at its usual place", firstUnreadRowKey(rows, unread = false, seenThrough = seen))
        assertNull("only messages after the seen mark count", firstUnreadRowKey(rows.take(1), unread = true, seenThrough = seen))
        assertNull("his own words, sent late or typed on the computer, are no news", firstUnreadRowKey(rows.takeLast(1), unread = true, seenThrough = seen))
        for (ownOrUnknown in listOf(messages.last().copy(sender = "Alex"), messages.last().copy(displayKind = "steer"),
            messages.last().copy(sender = "Alex", submissions = listOf("send-a"))))
            assertNull(firstUnreadRowKey(listOf(RenderedUnreadRow(ownOrUnknown.id, listOf(ownOrUnknown))), unread = true, seenThrough = seen))
        val notice = messages.last().copy(displayKind = "internal_notification")
        assertEquals("new-2", firstUnreadRowKey(listOf(RenderedUnreadRow(notice.id, listOf(notice))), unread = true, seenThrough = seen))
    }

    @Test fun unreadAnchorComesFromRenderedRowsAndCallGroups() {
        val seen = 1_700_000_100_000L
        val read = Message("read", "user", "Read line", sessionId = scope.session, recordedAt = seen - 5_000L)
        val firstCall = Message("call:call-1:user:1", "user", "Call line", sessionId = scope.session, recordedAt = seen - 1_000L)
        val laterCall = Message("call:call-1:assistant:2", "assistant", "New call line", sessionId = scope.session, recordedAt = seen + 2_000L)
        val merged = Message("tool-run", "assistant", "", sessionId = scope.session, recordedAt = seen + 3_000L)
        val learning = Message("learning", "assistant", "Learned line", sessionId = scope.session, recordedAt = seen + 9_000L, displayKind = "learning")
        val callGroups = mapOf(firstCall.id to CallTranscriptGroup("call-1", emptyList()))
        assertEquals("a call's events share one grouped row key", "call:call-1", transcriptRowKey(firstCall, callGroups))
        assertEquals("an ordinary row keeps its message id", "read", transcriptRowKey(read, callGroups))
        val rows = listOf(
            RenderedUnreadRow(transcriptRowKey(read, callGroups), listOf(read)),
            RenderedUnreadRow(transcriptRowKey(firstCall, callGroups), listOf(firstCall, laterCall)),
            RenderedUnreadRow(transcriptRowKey(merged, callGroups), listOf(merged)),
            RenderedUnreadRow(transcriptRowKey(learning, callGroups), listOf(learning)),
        )
        assertEquals("a later event in a call group anchors its rendered group row", "call:call-1",
            firstUnreadRowKey(rows, unread = true, seenThrough = seen))
        assertEquals("a folded tool-only row anchors its rendered row", "tool-run",
            firstUnreadRowKey(listOf(RenderedUnreadRow("tool-run", listOf(merged))), unread = true, seenThrough = seen))
        assertNull("a learning row is never an unread anchor",
            firstUnreadRowKey(listOf(RenderedUnreadRow("learning", listOf(learning))), unread = true, seenThrough = seen))
    }

    @Test fun replyQuoteSplitsFromTheDraftBodyAndSurvivesRequoting() {
        val quoted = quotedDraft("Earlier synthetic reply", "Answer with context")
        assertEquals("> Earlier synthetic reply\n\nAnswer with context", quoted)
        val parts = requireNotNull(replyQuoteParts(quoted))
        assertEquals("Earlier synthetic reply", parts.excerpt)
        assertEquals("Answer with context", parts.body)
        assertEquals(quoted.length, parts.prefixLength + parts.body.length)
        assertEquals("Answer with context", replyQuoteBody(quoted))
        assertNull("ordinary text stays ordinary", replyQuoteParts("Answer with context"))
        assertNull("a manual >50% stays text", replyQuoteParts(">50% done\n\nnext"))
        assertNull("a half-typed quote has no separator yet", replyQuoteParts("> Earlier synthetic reply"))
        val requoted = requireNotNull(replyQuoteParts(quotedDraft("Newer excerpt", replyQuoteBody(quoted))))
        assertEquals("Newer excerpt", requoted.excerpt)
        assertEquals("Answer with context", requoted.body)
        val shown = quotedFieldValue(TextFieldValue(quoted, TextRange(quoted.length)))
        assertEquals("the field shows only the reply's own words", "Answer with context", shown.text)
        assertEquals("the caret stays at the end of the body", TextRange(19), shown.selection)
        val edited = quotedDraftAfterEdit(TextFieldValue(quoted, TextRange(quoted.length)), TextFieldValue("Answer more", TextRange(11)))
        assertEquals("a body edit keeps the leading quote", "> Earlier synthetic reply\n\nAnswer more", edited.text)
        assertEquals(TextRange(edited.text.length), edited.selection)
        val plain = TextFieldValue("Plain note", TextRange(10))
        assertEquals("ordinary drafts pass through unchanged", plain, quotedDraftAfterEdit(plain, plain))
        fun after(sent: String, now: String) = typedAfterSend(sent, TextFieldValue(now, TextRange(now.length))).first.text
        assertEquals("typed into words that Send took: only the new letters", listOf("x", "e", "xy", "o", " more"),
            listOf("Said oncex", "Said oncee", "Saxyid once", "Said oonce", "Said once more").map { after("Said once", it) })
        assertEquals("rubbed out of them: nothing", listOf("", "", ""), listOf("Said onc", "Sad once", "").map { after("Said once", it) })
        assertEquals("other words in their place", "Said next", after("Said once", "Said next"))
        assertEquals("the sent quote stays with its message", listOf("x", "Said next"), listOf(quoted + "x", quoted.dropLast(replyQuoteParts(quoted)!!.body.length) + "Said next").map { after(quoted, it) })
        fun edits(sent: String, vararg now: String): List<String> { var left = sent
            return now.map { text -> typedAfterSend(left, TextFieldValue(text)).let { left = it.second; it.first.text } } }
        assertEquals("rubbed out of them and typed on", listOf("", "x", "xy"), edits("Said once", "Sad once", "Sad oncex", "Sad oncexy"))
        assertEquals("the field emptied, then the same letter again", listOf("", "a", "ab"), edits("a", "", "a", "ab"))
        assertEquals("other words under the sent quote, typed on", listOf("Other", "Other x"), quoted.dropLast(replyQuoteParts(quoted)!!.body.length).let { edits(quoted, it + "Other", it + "Other x") })
        val typed = TextFieldValue("Said once", TextRange(4), TextRange(0, 4))
        assertEquals("nothing sent: as typed", typed, typedAfterSend("", typed).first)
    }

    @Test fun quotedCompositionSurvivesFieldAndDraftEdits() {
        val quoted = quotedDraft("Earlier synthetic reply", "plan check")
        val prefixLength = requireNotNull(replyQuoteParts(quoted)).prefixLength
        val draft = TextFieldValue(
            quoted,
            selection = TextRange(prefixLength + 2, prefixLength + 4),
            composition = TextRange(prefixLength + 1, prefixLength + 4),
        )
        val shown = quotedFieldValue(draft)
        assertEquals("plan check", shown.text)
        assertEquals(TextRange(2, 4), shown.selection)
        assertEquals(TextRange(1, 4), shown.composition)

        val edited = quotedDraftAfterEdit(
            draft,
            TextFieldValue("plans check", TextRange(2, 5), TextRange(1, 5)),
        )
        assertEquals("> Earlier synthetic reply\n\nplans check", edited.text)
        assertEquals(TextRange(prefixLength + 2, prefixLength + 5), edited.selection)
        assertEquals(TextRange(prefixLength + 1, prefixLength + 5), edited.composition)
    }

    @Test fun replyDraftContentRequiresBodyOrAttachments() {
        val quoteOnly = quotedDraft("Earlier synthetic reply", "")
        assertEquals("> Earlier synthetic reply\n\n", quoteOnly)
        assertFalse(replyDraftHasContent(quoteOnly, hasAttachments = false))
        assertTrue("an attachment alone makes a quoted draft sendable", replyDraftHasContent(quoteOnly, hasAttachments = true))
        assertTrue(replyDraftHasContent(quotedDraft("Earlier synthetic reply", "Answer with context"), hasAttachments = false))
        assertFalse(replyDraftHasContent("", hasAttachments = false))
        assertTrue(replyDraftHasContent("", hasAttachments = true))
    }

    @Test fun quoteSurvivesPendingSendDraftOutboxAndAskAgainPayload() {
        val words = quotedDraft("Earlier synthetic reply", "Answer with context")
        val draft = Draft(words, selectionStart = words.length, selectionEnd = words.length)
        assertEquals(words, Draft.decode(draft.encode()).text)
        val send = PendingSend.create(scope, draft)
        val decoded = PendingSend.decode(scope, send.encode())
        assertEquals(words, decoded.draft.text)
        assertEquals(words, decoded.draft.wire.ifEmpty { decoded.draft.text })
        val again = askAgainBody(scope, decoded)
        assertEquals(scope.session, again.getString("session_id"))
        assertEquals(words, again.getString("message"))
    }

    @Test fun aLaterPostCannotPullFollowAwayFromTheLiveCallsBottom() {
        fun move(tail: TranscriptRowBox?, align: Boolean = true) = transcriptFollowMove(false, false, 0, 480, 3, tail, null, alignCall = align)
        assertEquals(TranscriptFollowMove.By(-200f), move(TranscriptRowBox(-420, 700)))
        assertNull(move(TranscriptRowBox(-420, 700), align = false))
        assertEquals(TranscriptFollowMove.By(60f), move(TranscriptRowBox(-160, 700)))
        assertNull(move(TranscriptRowBox(-220, 700)))
        assertEquals(TranscriptFollowMove.ToItem(3), move(null))
    }

    @Test fun followStopsAtTheFirstLineAndJumpResumesToTail() {
        assertNull("already at the tail", transcriptFollowMove(streaming = true, bypass = false, viewportTop = 0, visibleBottom = 800, targetIndex = 4,
            tail = TranscriptRowBox(offset = 700, size = 100), live = TranscriptRowBox(offset = 700, size = 100, isTail = true)))
        assertEquals("small tail delta follows while the first line has room", TranscriptFollowMove.By(80f),
            transcriptFollowMove(streaming = true, bypass = false, viewportTop = 0, visibleBottom = 800, targetIndex = 4,
                tail = TranscriptRowBox(offset = 120, size = 760), live = TranscriptRowBox(offset = 120, size = 760, isTail = true)))
        assertEquals("scrolling to the tail would push the first line off the top", TranscriptFollowMove.Stop,
            transcriptFollowMove(streaming = true, bypass = false, viewportTop = 0, visibleBottom = 800, targetIndex = 4,
                tail = TranscriptRowBox(offset = 40, size = 1200), live = TranscriptRowBox(offset = 40, size = 1200, isTail = true)))
        assertEquals("a first line at the top is the boundary", TranscriptFollowMove.Stop,
            transcriptFollowMove(streaming = true, bypass = false, viewportTop = 0, visibleBottom = 800, targetIndex = 4,
                tail = TranscriptRowBox(offset = 0, size = 1200), live = TranscriptRowBox(offset = 0, size = 1200, isTail = true)))
        assertEquals("Jump-to-latest bypasses the first-line stop for this reply", TranscriptFollowMove.By(700f),
            transcriptFollowMove(streaming = true, bypass = true, viewportTop = 0, visibleBottom = 800, targetIndex = 4,
                tail = TranscriptRowBox(offset = 300, size = 1200), live = TranscriptRowBox(offset = 300, size = 1200, isTail = true)))
        assertEquals("an off-screen tail is reached in one step", TranscriptFollowMove.ToItem(4),
            transcriptFollowMove(streaming = true, bypass = false, viewportTop = 0, visibleBottom = 800, targetIndex = 4, tail = null, live = null))
        assertEquals("a finished reply follows its tail normally", TranscriptFollowMove.By(80f),
            transcriptFollowMove(streaming = false, bypass = false, viewportTop = 0, visibleBottom = 800, targetIndex = 4,
                tail = TranscriptRowBox(offset = 120, size = 760), live = TranscriptRowBox(offset = 40, size = 1200, isTail = true)))
    }

    /** r29: the owner's own send stops the unread divider at the joined row that holds it, whichever member of the join was his last send. */
    @Test fun theUnreadDividerStopsAtAJoinedRowWithAnyOfHisOwnSendIds() {
        val seen = 1_700_000_100_000L
        val before = Message("read", "user", "Read line", sessionId = scope.session, recordedAt = seen - 1_000L)
        val joined = Message.from(json("row_id" to "row-joined", "role" to "user", "content" to "One\n\nTwo\n\nThree",
            "timestamp" to seen + 1_000L,
            "display_metadata" to json("submission_id" to "joined-1", "submission_ids" to JSONArray(listOf("joined-1", "joined-2", "joined-3")))),
            1, scope.session)
        val visible = listOf(IndexedValue(0, before), IndexedValue(1, joined))
        val rows = visible.map { (index, message) -> RenderedUnreadRow(message.id, listOf(message)) }
        for (own in listOf("joined-1", "joined-2", "joined-3")) {
            val ownRow = ownSendRowIndex(visible, own, null, seen)
            assertEquals("his own send $own stops at the joined row", 1, ownRow)
            assertNull("nothing before his own words is marked unread", firstUnreadRowKey(rows.take(ownRow), unread = true, seenThrough = seen))
        }
    }
}
