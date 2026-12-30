package dev.hermes.android.voice

import dev.hermes.android.ui.CallHistoryEntry
import dev.hermes.android.ui.HermesGlyphs
import dev.hermes.android.ui.CallHistoryGlyph
import dev.hermes.android.ui.CountdownRun
import dev.hermes.android.ui.MotionTier
import dev.hermes.android.ui.callHistoryGlyphOf
import dev.hermes.android.ui.callRibbonSegments
import dev.hermes.android.ui.countdownRingFraction
import dev.hermes.android.ui.moments
import dev.hermes.android.ui.phoneCountdownLetter
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Round 3, alive-calls S4 pass 1: the call's start stages, tool faces, hand-off badge, talk ribbon, history glyphs and countdown. */
class AliveCallsS4Test {
    @Test fun startStagesMoveFromHermesToVoiceToLiveAndTheTimerWaits() {
        val starting = CallState(active = true, state = "connecting", startedAt = 1_000L, callId = "call-1")
        assertEquals(0, starting.startStage)
        assertEquals(0L, starting.timerStartedAt())
        assertEquals("00:00", callTimerLabel(starting.timerStartedAt(), 30_000L))

        val hermes = starting.advanceStartStage(CALL_STAGE_HERMES, now = 2_000L)
        assertEquals(1, hermes.startStage)
        assertEquals(0L, hermes.timerStartedAt())
        assertTrue(hermes.isStarting())

        val voice = hermes.advanceStartStage(CALL_STAGE_VOICE, now = 3_000L)
        assertEquals(2, voice.startStage)
        assertEquals(0L, voice.timerStartedAt())

        val live = voice.withCallState("listening", now = 5_500L)
        assertEquals(3, live.startStage)
        assertEquals(5_500L, live.liveAt)
        assertEquals(5_500L, live.timerStartedAt())
        assertEquals("00:03", callTimerLabel(live.timerStartedAt(), 8_500L))
        assertFalse(live.isStarting())

        // A later stage never goes back, and a live call keeps its first live origin through speaking and reconnecting.
        assertEquals(live, live.advanceStartStage(CALL_STAGE_HERMES, now = 9_000L))
        assertEquals(5_500L, live.withCallState("speaking", now = 9_000L).liveAt)
        assertEquals(5_500L, live.withCallState("connecting", now = 9_000L).timerStartedAt())
        assertEquals(3, live.withCallState("connecting", now = 9_000L).startStage)
        // The attempt's start time stays as it was, so the lock screen and the overlay keep their identity check.
        assertEquals(1_000L, live.startedAt)
    }

    @Test fun theTimerAlsoWaitsWhenTheAdmissionIsStillEmpty() {
        val admitted = CallState(active = true, state = "connecting", startedAt = 100L, callId = "c").advanceStartStage(CALL_STAGE_HERMES)
        assertEquals("00:00", callTimerLabel(admitted.timerStartedAt(), 99_000L))
        val live = admitted.withCallState("speaking", now = 4_000L)
        assertEquals("00:02", callTimerLabel(live.timerStartedAt(), 6_000L))
    }

    @Test fun everyCallToolWearsTheKitsOwnGlyphForItsFamily() {
        // The chip reads the kit's map, so one tool looks the same in the chat, the drawer and a call (review Should 7).
        assertEquals("Web", HermesGlyphs.toolFamily("web_search").name)
        assertEquals("Web", HermesGlyphs.toolFamily("hermes_search").name)
        assertEquals("Mcp", HermesGlyphs.toolFamily("mcp__gmail__search_messages").name)
        assertEquals("Mcp", HermesGlyphs.toolFamily("discover_tools").name)
        assertEquals("File", HermesGlyphs.toolFamily("write_file").name)
        assertEquals("Memory", HermesGlyphs.toolFamily("hermes_memory").name)
        assertEquals("Memory", HermesGlyphs.toolFamily("hermes_context").name)
        assertEquals("Skill", HermesGlyphs.toolFamily("hermes_skills").name)
        assertEquals("Phone", HermesGlyphs.toolFamily("beacon_call_user").name)
        assertEquals("Phone", HermesGlyphs.toolFamily("phone_call").name)
        assertEquals("Phone", HermesGlyphs.toolFamily("phone_contacts_search").name)
        assertEquals("Helper", HermesGlyphs.toolFamily("beacon_continue_call_work").name)
        assertEquals("Phone", HermesGlyphs.toolFamily("agent_phone").name)
        assertEquals("Message", HermesGlyphs.toolFamily("beacon_email_draft").name)
        assertEquals("Mcp", HermesGlyphs.toolFamily("mcp__strange_service__do_thing").name)
        assertEquals("Other", HermesGlyphs.toolFamily("unseen_tool").name)
        assertEquals(HermesGlyphs.tool(HermesGlyphs.ToolFamily.Phone), HermesGlyphs.toolGlyph("beacon_call_user"))
    }

    @Test fun anAdmittedHandoffSetsTheBadgeAndItsCallbackShowsTheCallBackMark() {
        val admitted = requireNotNull(CallHandoff.from(JSONObject()
            .put("tool_name", "hermes_work").put("request_id", "handoff-1").put("status", "started"), now = 1_000L))
        assertTrue(admitted.running)
        val running = mergeCallHandoff(emptyList(), admitted)
        val badge = requireNotNull(callHandoffBadge(running, 1_500L))
        assertEquals(CallHandoffBadgeKind.Running, badge.kind)
        assertEquals(1, badge.count)
        assertTrue("the one-line notice shows for its first 3 s", badge.chip)
        assertFalse(callHandoffBadge(running, 4_001L)!!.chip)

        val done = requireNotNull(CallHandoff.from(JSONObject()
            .put("tool_name", "hermes_work").put("request_id", "handoff-1").put("status", "completed")
            .put("callback_consent", "requested"), now = 5_000L))
        val finished = mergeCallHandoff(running, done)
        val callback = requireNotNull(callHandoffBadge(finished, 5_500L))
        assertEquals(CallHandoffBadgeKind.Callback, callback.kind)
        assertEquals(0, callback.count)
        assertFalse(callback.chip)
        assertNull("the result mark clears after 4 s", callHandoffBadge(finished, 9_001L))

        val plain = mergeCallHandoff(running, done.copy(callback = false))
        assertEquals(CallHandoffBadgeKind.Done, requireNotNull(callHandoffBadge(plain, 5_500L)).kind)
        // One job still running keeps the badge up while another has finished.
        val second = CallHandoff.from(JSONObject().put("tool_name", "hermes_follow").put("request_id", "handoff-2").put("status", "running"), now = 6_000L)!!
        val both = mergeCallHandoff(finished, second)
        val bothBadge = requireNotNull(callHandoffBadge(both, 6_200L))
        assertEquals(CallHandoffBadgeKind.Running, bothBadge.kind)
        assertEquals(1, bothBadge.count)
        // A tool receipt that is not a hand-off never becomes one.
        assertNull(CallHandoff.from(JSONObject().put("tool_name", "mcp__gmail__send").put("request_id", "r").put("status", "completed")))
    }

    @Test fun underStillTheBadgeIsKeptWithoutTheFlight() {
        val still = MotionTier.Still
        val full = MotionTier.Full
        assertFalse("Still drops the flight", still.moments())
        assertTrue("Full keeps the flight", full.moments())
        val running = listOf(CallHandoff("handoff-1", "hermes_work", "started", at = 1_000L))
        assertEquals(CallHandoffBadgeKind.Running, requireNotNull(callHandoffBadge(running, 1_200L)).kind)
    }

    @Test fun threeSpokenTurnsDrawThreeWeightedRibbonSegments() {
        val lines = listOf(
            CallTranscript("call-1:user:1", "user", "What is on my calendar today", turnId = "1"),
            CallTranscript("call-1:assistant:1", "assistant", "You have one meeting at three and two reminders after it", turnId = "1"),
            CallTranscript("call-1:user:2", "user", "Move it", turnId = "2"),
        )
        val segments = callRibbonSegments(lines)
        assertEquals(3, segments.size)
        assertEquals(listOf(false, true, false), segments.map { it.beacon })
        assertEquals(1f, segments.sumOf { it.weight.toDouble() }.toFloat(), 0.0001f)
        assertTrue("a longer spoken turn is wider: $segments", segments[1].weight > segments[2].weight)
        assertTrue("interrupted or empty lines do not draw", callRibbonSegments(lines + CallTranscript("x", "user", "", turnId = "3")).size == 3)
    }

    @Test fun callHistoryRowsChooseAGlyphByTheirReasonAndDirection() {
        fun entry(reason: String? = null, state: String = "completed", direction: String = "outgoing", notice: String? = null) =
            CallHistoryEntry("c1", direction, state, 1_000L, 30L, "gemini", "chat-1", reason, notice)
        assertEquals(CallHistoryGlyph.CheckIn, callHistoryGlyphOf(entry(reason = "Owner-requested check-up")))
        assertEquals(CallHistoryGlyph.WatchAlert, callHistoryGlyphOf(entry(notice = "notice-1")))
        assertEquals(CallHistoryGlyph.CallBack, callHistoryGlyphOf(entry(reason = "Missed scheduled callback: Standup")))
        assertEquals(CallHistoryGlyph.Missed, callHistoryGlyphOf(entry(state = "missed", direction = "incoming")))
        assertEquals(CallHistoryGlyph.Incoming, callHistoryGlyphOf(entry(direction = "incoming")))
        assertEquals(CallHistoryGlyph.Outgoing, callHistoryGlyphOf(entry()))
        // A missed check-in keeps its own glyph, and the error tone comes from the row's missed state.
        assertEquals(CallHistoryGlyph.CheckIn, callHistoryGlyphOf(entry(reason = "Owner-requested check-up", state = "missed")))
    }

    @Test fun countdownRingFollowsRealTimeAndStepsUnderReducedMotion() {
        val run = CountdownRun(seconds = 3, elapsed = 1_000L, left = 2, cancel = {}, callNow = {}, dismiss = {})
        assertEquals(2f / 3f, countdownRingFraction(run, motionEnabled = true), 0.0001f)
        assertEquals(2f / 3f, countdownRingFraction(run, motionEnabled = false), 0.0001f)
        val mid = CountdownRun(seconds = 3, elapsed = 1_250L, left = 2, cancel = {}, callNow = {}, dismiss = {})
        assertEquals(1f - 1_250f / 3_000f, countdownRingFraction(mid, motionEnabled = true), 0.0001f)
        assertEquals(2f / 3f, countdownRingFraction(mid, motionEnabled = false), 0.0001f)
        assertEquals("M", phoneCountdownLetter(PhoneApprovalText("Call Mona Test", "Mona Test")))
        assertEquals("M", phoneCountdownLetter(PhoneApprovalText("Call Mona Test", "+966501234567")))
        assertEquals("#", phoneCountdownLetter(PhoneApprovalText("Call +966501234567", "+966501234567")))
    }
}
