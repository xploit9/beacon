package dev.hermes.android.ui

import org.junit.Assert.*
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

class ConversationPositionTest {
    @Test fun findStaysAtItsMatchWhenAReplyWithTheWordIsSaved() {
        val matches = listOf("a", "b", "c", "d")
        assertEquals("Find opens at the newest", 0, findPosition(matches, "" to 0))
        assertEquals("a step to an older one", 2, findPosition(matches, "" to 2))
        assertEquals("the reply is one more match after it", 3, findPosition(matches + "reply", "b" to 2))
        assertEquals("also from the newest", 1, findPosition(matches + "reply", "d" to 0))
        assertEquals("a match that went leaves its place", 2, findPosition(listOf("a", "b", "c", "d2"), "gone" to 2))
        assertEquals("fewer matches", 0, findPosition(listOf("a"), "gone" to 2))
        assertEquals(0, findPosition(emptyList(), "gone" to 2))
    }

    private val utc = TimeZone.getTimeZone("UTC")

    @Test fun newHistoryMeasuresAtTailInsteadOfFlashingTheFirstMessage() {
        // P2-11: the bottom of the last row, not its top: a last message taller than the screen opens at its end, as the follow would leave it.
        assertEquals(1 to END_OF_LAST_ROW, initialConversationPosition(listOf("a", "b"), "", 0, 0))
    }
    @Test fun aColdReadingPlaceFollowsTheUidAndAnOldDraftStillUsesItsIndex() {
        val wire = """{"anchor":1,"anchor_offset":42,"anchor_id":"22","anchor_uid":"protected-uid"}"""
        val draft = dev.hermes.android.core.Draft.decode(wire)
        val persisted = org.json.JSONObject(draft.encode())
        assertEquals("protected-uid", persisted.optString("anchor_uid"))
        val key = readingAnchorId(draft.anchorId, draft.anchorUid) { if (it == "protected-uid") "122" else null }
        assertEquals(2 to 42, initialConversationPosition(listOf("10", "summary", "122"), key, draft.anchor, draft.anchorOffset))
        assertEquals("after:122", readingAnchorId("after:22", draft.anchorUid) { "122" })
        val old = dev.hermes.android.core.Draft.decode(wire.substringBefore(",\"anchor_uid\"") + "}")
        assertEquals(1 to 42, initialConversationPosition(listOf("10", "summary", "122"), old.anchorId, old.anchor, old.anchorOffset))
    }
    @Test fun savedDurableAnchorSurvivesInsertedMessages() {
        assertEquals(2 to 42, initialConversationPosition(listOf("new", "a", "b"), "b", 1, 42))
    }
    @Test fun removedAnchorFallsBackWithinTheCurrentHistory() {
        assertEquals(1 to 0, initialConversationPosition(listOf("a", "b"), "removed", 99, -10))
        assertEquals(0 to 0, initialConversationPosition(emptyList(), "a", 2, 40))
    }
    @Test fun anchorIdBeatsStaleIndexAndEmptyHistoryHasNoAnchor() {
        assertEquals(0, anchoredIndex(listOf("a", "b", "c"), "a", 2))
        assertEquals(2, anchoredIndex(listOf("a", "b", "c"), "gone", 9))
        assertEquals(0, anchoredIndex(listOf("a", "b", "c"), "gone", -4))
        assertNull(anchoredIndex(emptyList(), "a", 0))
    }
    @Test fun aPlaceInTheReplyBeingWrittenIsNamedByTheRowBeforeIt() {
        val ids = listOf("a", "b", "c")
        assertEquals("b", placeId(ids, 1))
        assertEquals("nothing saved names no place", "", placeId(emptyList(), 0))
        val place = placeId(ids, 3)
        assertEquals("the reply stands after the last saved row", 3, anchoredIndex(ids, place, 3))
        assertEquals("another card stands above the rows", 4, anchoredIndex(ids, place, 4))
        assertEquals("saved, it opens at its first row, also when older rows left the page", 1, anchoredIndex(listOf("c", "tool", "answer"), place, 3))
        assertEquals("the row before it is gone", 3, anchoredIndex(listOf("x", "y"), place, 3))
        assertEquals("a place without a name still opens", 2, anchoredIndex(ids, "", 9))
        assertTrue(holdsPlace(ids, place, replyRuns = true))
        assertFalse("nothing runs", holdsPlace(ids, place, replyRuns = false))
        assertFalse("the next reply, with as many rows as before", holdsPlace(listOf("c", "answer", "asked"), place, replyRuns = true))
        assertTrue("a saved row is always held", holdsPlace(ids, "b", replyRuns = false))
        assertFalse(holdsPlace(ids, "", replyRuns = true))
    }
    @Test fun appendedMessagesDoNotMoveAReaderOfOlderMessages() {
        val before = listOf("m1", "m2", "m3")
        val after = before + listOf("m4", "m5")
        assertEquals(1 to 30, initialConversationPosition(before, "m2", 1, 30))
        // The anchor id wins over a stale saved index, offset preserved, however many messages were appended.
        assertEquals(1 to 30, initialConversationPosition(after, "m2", 99, 30))
        assertFalse(followsTail(userAtTail = true, autoFollowSetting = true, hasSavedAnchor = true))
        assertFalse(followsTail(userAtTail = true, autoFollowSetting = false, hasSavedAnchor = false))
        assertTrue(followsTail(userAtTail = true, autoFollowSetting = true, hasSavedAnchor = false))
    }
    @Test fun expandingAToolYieldsFollowAndCollapsingDoesNotRearmIt() {
        assertFalse(followAfterToolToggle(following = true, expanded = true))
        assertFalse(followAfterToolToggle(following = false, expanded = false))
        assertTrue(followAfterToolToggle(following = true, expanded = false))
    }

    private fun outcome(name: String = "terminal", status: String = "", isError: Boolean = false, result: String? = null, explicit: Boolean = false, streaming: Boolean = false) =
        toolOutcome(name, status, isError, result, explicit, streaming)

    @Test fun aStoredToolWithNoCompletionIsUnknownNotRunningOrSuccessful() {
        assertEquals(ToolOutcome.NoResult, outcome())
        assertEquals(ToolOutcome.NoResult, outcome(result = "  "))
    }
    @Test fun onlyALiveOpenToolIsRunning() {
        assertEquals(ToolOutcome.Running, outcome(streaming = true))
        // An old completed call stays completed even while a turn streams.
        assertEquals(ToolOutcome.Completed, outcome(result = "total 0", explicit = true, streaming = true))
        assertEquals(ToolOutcome.Completed, outcome(explicit = true, streaming = true))
    }
    @Test fun anExplicitButEmptyCompletionIsCompleted() {
        assertEquals(ToolOutcome.Completed, outcome(result = "", explicit = true))
        assertEquals(ToolOutcome.Completed, outcome(status = "completed"))
    }
    @Test fun errorsComeFromIsErrorAndFailedStatesOnly() {
        assertEquals(ToolOutcome.Failed, outcome(status = "done", isError = true, result = "exit 1", explicit = true))
        assertEquals(ToolOutcome.Failed, outcome(status = "denied", result = "x"))
        // is_error=false with a completion marker is a success, not a failure.
        assertEquals(ToolOutcome.Completed, outcome(isError = false, result = "oops", explicit = true))
    }
    @Test fun runningAndPreparingStatusesShowOnlyWhileTheTurnStreams() {
        assertEquals(ToolOutcome.Running, outcome(status = "running", streaming = true))
        assertEquals(ToolOutcome.Preparing, outcome(status = "generating", streaming = true))
        assertEquals(ToolOutcome.Preparing, outcome(status = "preparing", streaming = true))
        // A persisted running/generating status with nothing terminal is unknown, not still running.
        assertEquals(ToolOutcome.NoResult, outcome(status = "running"))
        assertEquals(ToolOutcome.NoResult, outcome(status = "generating"))
    }
    @Test fun terminalEvidenceWinsOverTheStaleStartStatusItWasMergedInto() {
        // tool.start set status=running; the same-id tool.complete later merged result/is_error without clearing it.
        assertEquals(ToolOutcome.Completed, outcome(status = "running", result = "total 0", explicit = true, streaming = true))
        assertEquals(ToolOutcome.Completed, outcome(status = "running", result = "", explicit = true))
        assertEquals(ToolOutcome.Completed, outcome(status = "generating", result = "ok", explicit = true))
        assertEquals(ToolOutcome.Failed, outcome(status = "running", isError = true, result = "boom", explicit = true, streaming = true))
        assertEquals(ToolOutcome.Dispatched, outcome("delegate_task", status = "running", result = """{"status":"dispatched"}""", explicit = true))
    }
    @Test fun aPartialPreviewIsNeverTerminalEvidence() {
        // The caller passes only result/output as [result]; a live call that has just a preview stays Running.
        assertEquals(ToolOutcome.Running, outcome(status = "running", result = null, explicit = false, streaming = true))
        assertEquals(ToolOutcome.NoResult, outcome(result = null, explicit = false, streaming = false))
    }
    @Test fun aDispatchedDelegationIsNotFinished() {
        val dispatched = """{"status":"dispatched","child":"abc"}"""
        assertEquals(ToolOutcome.Dispatched, outcome("delegate_task", "completed", result = dispatched))
        assertEquals(ToolOutcome.Dispatched, outcome("delegate_task", result = """{"mode":"background"}""", explicit = true))
        assertEquals(ToolOutcome.Completed, outcome("delegate_task", result = """{"status":"done"}""", explicit = true))
        assertEquals(ToolOutcome.Completed, outcome("terminal", result = dispatched, explicit = true))
        assertEquals(ToolOutcome.Failed, outcome("delegate_task", isError = true, result = dispatched, explicit = true))
    }

    @Test fun dispatchIsReadFromParsedJsonNotFromSubstrings() {
        assertEquals(ToolOutcome.Dispatched, outcome("delegate_task", result = """{ "status" : "dispatched" }""", explicit = true))
        assertEquals(ToolOutcome.Completed, outcome("delegate_task", result = "not json at all", explicit = true))
        assertEquals(ToolOutcome.Completed, outcome("delegate_task", result = """["dispatched"]""", explicit = true))
        // The word only appears inside another field, so the call is not a dispatch.
        assertEquals(ToolOutcome.Completed, outcome("delegate_task", result = """{"note":"status\":\"dispatched"}""", explicit = true))
        assertFalse(isDetachedDispatch("delegate_task", null))
        assertFalse(isDetachedDispatch("delegate_task", "  "))
    }
    @Test fun dispatchStatusAndModeAreNormalized() {
        assertTrue(isDetachedDispatch("delegate_task", """{"status":" Dispatched "}"""))
        assertTrue(isDetachedDispatch("delegate_task", """{"mode":"BACKGROUND"}"""))
        assertFalse(isDetachedDispatch("delegate_task", """{"status":"dispatching","mode":"foreground"}"""))
        assertFalse(isDetachedDispatch("Delegate_Task", """{"status":"dispatched"}"""))
    }

    @Test fun timeLabelUsesRelayFormatForSecondsAndMillis() {
        assertEquals("10:30 AM", messageTimeLabel(1_776_421_800L, utc, Locale.US))
        assertEquals("10:30 AM", messageTimeLabel(1_776_421_800_000L, utc, Locale.US))
    }
    @Test fun cachedTimeLabelFollowsClockModeAndMutableTimeZone() {
        val zone = java.util.SimpleTimeZone(0, "synthetic")
        val instant = 1_776_421_800L
        assertEquals("10:30 AM", messageTimeLabel(instant, zone, Locale.US))
        assertEquals("10:30", messageTimeLabel(instant, zone, Locale.US, is24Hour = true))
        zone.rawOffset = 3_600_000
        assertEquals("11:30 AM", messageTimeLabel(instant, zone, Locale.US))
        assertEquals("10:30 AM", messageTimeLabel(instant, utc, Locale.US))
    }
    @Test fun missingTimesShowNothingRatherThanTheCurrentTime() {
        assertNull(messageTimeLabel(0, utc, Locale.US))
        // Same instant in another zone is a different wall-clock time, in the afternoon.
        assertEquals("3:30 PM", messageTimeLabel(1_776_421_800L, TimeZone.getTimeZone("Asia/Karachi"), Locale.US))
        assertNull(messageTimeLabel(-5, utc, Locale.US))
        assertEquals(0L, epochMillis(0))
    }
    @Test fun durationIsTheNativeDurationSecondsOrNothing() {
        assertEquals("3.1s", toolDurationLabel(3.14))
        assertEquals("0.0s", toolDurationLabel(0.0))
        assertNull(toolDurationLabel(null))
        assertNull(toolDurationLabel(-1.0))
        assertNull(toolDurationLabel(Double.NaN))
        assertNull(toolDurationLabel(Double.POSITIVE_INFINITY))
    }
    @Test fun truncationNeverSplitsASurrogatePair() {
        val smile = "😀"
        val cut = boundedDetail("a${smile}b", limit = 2)
        assertEquals("a\n… 3 more characters not shown", cut)
        assertEquals("a$smile\n… 1 more characters not shown", boundedDetail("a${smile}b", limit = 3))
        assertFalse(cut.any { it.isSurrogate() })
    }
    @Test fun fullDetailKeepsNewlines() {
        val full = (1..80).joinToString("\n") { "line $it " + "x".repeat(20) }
        assertTrue(full.length > 700)
        assertEquals(full, boundedDetail(full))
        assertTrue(boundedDetail(full).contains('\n'))
    }
    @Test fun onlyAPathologicallyLargeDetailIsCutAndSaysSo() {
        val huge = "y".repeat(ToolDetailLimit + 25)
        val shown = boundedDetail(huge)
        assertTrue(shown.endsWith("25 more characters not shown"))
        assertEquals(ToolDetailLimit, shown.takeWhile { it == 'y' }.length)
    }
    @Test fun largeToolDetailsRevealInBoundedPages() {
        assertEquals(ToolDetailPageSize * 2, nextToolDetailLimit(ToolDetailPageSize))
        assertEquals(ToolDetailLimit, nextToolDetailLimit(ToolDetailLimit - 1))
        assertEquals(ToolDetailLimit, nextToolDetailLimit(ToolDetailLimit))
    }

    @Test fun quotingKeepsOneBoundedLineAboveTheDraft() {
        assertEquals("first line second", quoteExcerpt("  first line\n\n  second "))
        val long = quoteExcerpt("word ".repeat(100))
        assertEquals(240, long.length); assertTrue(long.endsWith("…"))
        assertEquals("", quoteExcerpt(" \n "))
        assertEquals("> said this\n\nmy reply", quotedDraft("said this", "my reply"))
    }

    @Test fun dayDividersFollowLocalMidnightAcrossAShortDayAndAnOutOfOrderPage() {
        val zone = TimeZone.getTimeZone("America/New_York")
        fun at(value: String) = java.time.Instant.parse(value).toEpochMilli()
        val now = at("2025-03-10T04:15:00Z")
        val yesterday = at("2025-03-09T05:01:00Z")
        val dates = listOf("before" to (yesterday - 120_000), "start" to yesterday, "end" to (now - 1_000_000),
            "today" to now, "earlier" to yesterday, "again" to now)
        assertEquals(mapOf("before" to "Sat, Mar 8", "start" to "Yesterday", "today" to "Today",
            "earlier" to "Yesterday", "again" to "Today"), messageDayStarts(dates, now, zone, Locale.US))
    }

    @Test fun dayDividersMarkTheFirstMessageOfEachDay() {
        val now = 1_760_000_000_000L // 2025-10-09 08:53 UTC
        val day = 86_400L
        val times = listOf("old" to now / 1000 - 400 * day, "a" to now / 1000 - 2 * day, "b" to now / 1000 - 2 * day + 60, "untimed" to 0L,
            "y" to now / 1000 - day, "t1" to now / 1000 - 30, "t2" to now / 1000)
        assertEquals(mapOf("old" to "Sep 4, 2024", "a" to "Tue, Oct 7", "y" to "Yesterday", "t1" to "Today"), messageDayStarts(times, now, utc, Locale.US))
        assertTrue(messageDayStarts(listOf("x" to 0L), now, utc, Locale.US).isEmpty())
    }

    @Test fun aSharedConversationNamesBothSidesAndSkipsToolRows() {
        val text = conversationShareText(listOf("user" to "Hi", "tool" to "{}", "assistant" to " Hello ", "assistant" to " ", "system" to "x"), "Nova")
        assertEquals("You: Hi\n\nNova: Hello", text)
    }

    @Test fun aSharedConversationUsesTheLocalizedUserLabel() {
        val messages = listOf("user" to "Hola", "assistant" to "Buenos días")
        assertEquals("Tú: Hola\n\nAcademic: Buenos días", conversationShareText(messages, "Academic", "Tú"))
    }
}
