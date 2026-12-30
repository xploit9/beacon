package dev.hermes.android.ui

import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import dev.hermes.android.ChatState
import dev.hermes.android.Message
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BeaconHapticsTest {
    private class RecordingHaptic : HapticFeedback {
        val types = mutableListOf<HapticFeedbackType>()
        override fun performHapticFeedback(hapticFeedbackType: HapticFeedbackType) { types += hapticFeedbackType }
    }

    @Test fun disabledHapticsFireNothing() {
        val fired = mutableListOf<BeaconHaptic>()
        val haptics = BeaconHaptics(false) { fired += it }
        assertFalse(haptics.send())
        assertFalse(haptics.toggled(true))
        assertFalse(haptics.toggled(false))
        assertFalse(haptics.allow())
        assertFalse(haptics.deny())
        assertFalse(haptics.needsYou())
        assertFalse(haptics.finished(9))
        assertFalse(haptics.failed())
        assertTrue(fired.isEmpty())
    }

    @Test fun eachDirectTapFiresOnceEvenInARapidSequence() {
        val fired = mutableListOf<BeaconHaptic>()
        val haptics = BeaconHaptics(true) { fired += it }
        assertTrue(haptics.send())
        assertTrue(haptics.send())
        assertTrue(haptics.allow())
        assertTrue(haptics.deny())
        assertEquals(listOf(BeaconHaptic.Send, BeaconHaptic.Send, BeaconHaptic.Allow, BeaconHaptic.Deny), fired)
    }

    @Test fun switchesUseTheOnAndOffHaptics() {
        val fired = mutableListOf<BeaconHaptic>()
        val haptics = BeaconHaptics(true) { fired += it }
        haptics.toggled(true)
        haptics.toggled(false)
        assertEquals(listOf(BeaconHaptic.ToggleOn, BeaconHaptic.ToggleOff), fired)
    }

    @Test fun theTapAndAppMomentsMapToDistinctSystemHapticTypes() {
        val feedback = RecordingHaptic()
        val perform = feedback.rememberPerform()
        listOf(
            BeaconHaptic.Send to HapticFeedbackType.Confirm,
            BeaconHaptic.ToggleOn to HapticFeedbackType.ToggleOn,
            BeaconHaptic.ToggleOff to HapticFeedbackType.ToggleOff,
            BeaconHaptic.Allow to HapticFeedbackType.Confirm,
            BeaconHaptic.Deny to HapticFeedbackType.Reject,
            BeaconHaptic.NeedsYou to HapticFeedbackType.GestureThresholdActivate,
            BeaconHaptic.Finished to HapticFeedbackType.Confirm,
            BeaconHaptic.Failed to HapticFeedbackType.Reject,
        ).forEach { (kind, type) ->
            feedback.types.clear()
            perform(kind)
            assertEquals("$kind uses $type", listOf(type), feedback.types)
        }
    }

    @Test fun appMomentsShareOneGateOfOneAndAHalfSeconds() {
        assertEquals(1_500L, HapticGapMillis)
        assertEquals(5L, WatchedJobSeconds)
        val gate = HapticGate()
        assertTrue("the first app moment buzzes", gate.ask(1_000))
        assertFalse("a second inside the gap is silent", gate.ask(1_999))
        assertTrue("at exactly 1.5 s it may buzz again", gate.ask(2_500))
        val now = longArrayOf(1_000)
        val fired = mutableListOf<BeaconHaptic>()
        val haptics = BeaconHaptics(true, clock = { now[0] }) { fired += it }
        assertTrue("a needs-you arrival buzzes", haptics.needsYou())
        now[0] = 2_000
        assertFalse("a failure inside the gap is silent", haptics.failed())
        now[0] = 2_500
        assertTrue("a finish after the gap buzzes again", haptics.finished(6))
        assertEquals(listOf(BeaconHaptic.NeedsYou, BeaconHaptic.Finished), fired)
        val burst = mutableListOf<BeaconHaptic>()
        applyChatMoments(listOf(ChatHapticMoment.NeedsYou, ChatHapticMoment.Failed), BeaconHaptics(true, clock = { 500 }) { burst += it })
        assertEquals("a burst in one snapshot becomes one buzz", listOf(BeaconHaptic.NeedsYou), burst)
    }

    @Test fun aTapNeverWaitsForTheAppMomentGateAndNeverResetsIt() {
        val now = longArrayOf(1_000)
        val fired = mutableListOf<BeaconHaptic>()
        val haptics = BeaconHaptics(true, clock = { now[0] }) { fired += it }
        assertTrue(haptics.needsYou())
        now[0] = 1_200
        assertTrue("a tap inside the app gap still buzzes at once", haptics.send())
        assertTrue(haptics.toggled(true))
        assertTrue(haptics.allow())
        assertTrue(haptics.deny())
        now[0] = 1_500
        assertFalse("the taps did not reset the app gap", haptics.failed())
        now[0] = 2_500
        assertTrue("the gap runs from the last app buzz", haptics.failed())
        assertEquals(
            listOf(BeaconHaptic.NeedsYou, BeaconHaptic.Send, BeaconHaptic.ToggleOn, BeaconHaptic.Allow, BeaconHaptic.Deny, BeaconHaptic.Failed),
            fired,
        )
    }

    @Test fun aWatchedJobBuzzesOnlyAfterMoreThanFiveSeconds() {
        val now = longArrayOf(0)
        val fired = mutableListOf<BeaconHaptic>()
        val haptics = BeaconHaptics(true, clock = { now[0] }) { fired += it }
        assertFalse("a quick job is noise", haptics.finished(0))
        assertFalse("exactly five seconds stays quiet", haptics.finished(5))
        assertTrue("past five seconds buzzes", haptics.finished(6))
        now[0] = 1_000
        assertFalse("the same 1.5 s gate applies to a finish", haptics.finished(9))
        assertEquals(listOf(BeaconHaptic.Finished), fired)
    }

    @Test fun passiveLearningNoteAndCronPostFireNothing() {
        val names = BeaconHaptic.entries.map { it.name.lowercase() }
        assertTrue("a learning note is passive", names.none { it.contains("learn") })
        assertTrue("a scheduled post is passive", names.none { it.contains("schedule") || it.contains("cron") })
        assertTrue("another chat is passive", names.none { it.contains("chat") || it.contains("other") })
        val moments = BeaconChatMoments()
        assertTrue(moments.observe(ChatState(sessionId = "s1"), 0).isEmpty())
        val learning = Message(id = "note-1", role = "assistant", text = "Skill created", displayKind = "learning")
        val cron = Message(id = "cron-1", role = "assistant", text = "Scheduled post", displayKind = "cron_delivery")
        val passive = moments.observe(ChatState(sessionId = "s1", messages = listOf(learning, cron)), 10)
        assertTrue("a learning note or cron post has no haptic moment", passive.isEmpty())
        val other = BeaconChatMoments()
        other.observe(ChatState(sessionId = "s1"), 0)
        assertTrue("another chat's events never buzz", other.observe(ChatState(sessionId = "s2", messages = listOf(learning, cron)), 20).isEmpty())
    }

    @Test fun needsYouBuzzesOnArrivalAndStaysQuietOnReopenOrUpdates() {
        val moments = BeaconChatMoments()
        val base = ChatState(sessionId = "s1")
        assertTrue(moments.observe(base, 0).isEmpty())
        val approval = JSONObject().put("approval_id", "a1").put("description", "Run a command")
        assertEquals(listOf(ChatHapticMoment.NeedsYou), moments.observe(base.copy(approval = approval), 10))
        val updated = JSONObject(approval.toString()).put("description", "Run a command now")
        assertEquals("the same approval updated stays quiet", emptyList<ChatHapticMoment>(), moments.observe(base.copy(approval = updated), 20))
        val second = JSONObject().put("approval_id", "a2")
        assertEquals("a second waiting approval is a new arrival", listOf(ChatHapticMoment.NeedsYou), moments.observe(base.copy(approval = approval, waitingApprovals = listOf(second)), 30))
        assertEquals("promoting the waiting one does not buzz again", emptyList<ChatHapticMoment>(), moments.observe(base.copy(approval = second), 40))
        val clarify = JSONObject().put("clarify_id", "q1")
        assertEquals(listOf(ChatHapticMoment.NeedsYou), moments.observe(base.copy(approval = second, clarification = clarify), 50))
        val connection = JSONObject().put("op_id", "op1")
        assertEquals(listOf(ChatHapticMoment.NeedsYou), moments.observe(base.copy(approval = second, clarification = clarify, connection = connection), 60))
        val reopened = BeaconChatMoments()
        assertTrue("reopening a chat with a waiting approval is quiet", reopened.observe(base.copy(approval = approval), 0).isEmpty())
    }

    @Test fun aWatchedReplyFinishingAfterMoreThanFiveSecondsFiresOnce() {
        val moments = BeaconChatMoments()
        val user = Message(id = "u1", role = "user", text = "Hello")
        val reply = Message(id = "a1", role = "assistant", text = "Done")
        val start = ChatState(sessionId = "s1", messages = listOf(user))
        assertTrue(moments.observe(start, 1_000).isEmpty())
        val running = start.copy(streamId = "stream-1")
        assertTrue(moments.observe(running, 2_000).isEmpty())
        assertTrue("a live-text frame does not disturb the watch clock", moments.observe(running.copy(liveText = "partial"), 3_000).isEmpty())
        val finished = running.copy(streamId = "", messages = listOf(user, reply))
        assertEquals(listOf(ChatHapticMoment.WatchedJobFinished(6)), moments.observe(finished, 8_000))
        assertTrue("the settled state does not buzz again", moments.observe(finished, 8_100).isEmpty())
        val exact = BeaconChatMoments()
        exact.observe(start, 0)
        exact.observe(start.copy(streamId = "stream-2"), 1_000)
        assertEquals(listOf(ChatHapticMoment.WatchedJobFinished(5)), exact.observe(start.copy(streamId = "", messages = listOf(user, reply)), 6_000))
        val over = BeaconChatMoments()
        over.observe(start, 0)
        over.observe(start.copy(streamId = "stream-3"), 1_000)
        assertEquals(listOf(ChatHapticMoment.WatchedJobFinished(6)), over.observe(start.copy(streamId = "", messages = listOf(user, reply)), 6_001))
        val stopped = Message(id = "a2", role = "assistant", text = "partial", interrupted = true)
        val stoppedRun = BeaconChatMoments()
        stoppedRun.observe(start, 0)
        stoppedRun.observe(start.copy(streamId = "stream-4"), 1_000)
        assertTrue("a stopped reply is not a finished job", stoppedRun.observe(start.copy(streamId = "", messages = listOf(user, stopped)), 8_000).isEmpty())
    }

    @Test fun aFailedTurnBuzzesRejectAndNeverCountsAsAFinishedJob() {
        val moments = BeaconChatMoments()
        val user = Message(id = "u1", role = "user", text = "Hello")
        assertTrue(moments.observe(ChatState(sessionId = "s1"), 0).isEmpty())
        val failed = Message(id = "f1", role = "assistant", text = "failed", displayKind = "failed_turn")
        val running = ChatState(sessionId = "s1", messages = listOf(user), streamId = "stream-1")
        assertTrue(moments.observe(running, 1_000).isEmpty())
        assertEquals(listOf(ChatHapticMoment.Failed), moments.observe(running.copy(streamId = "", messages = listOf(user, failed)), 8_000))
        assertTrue("the same failed turn stays quiet", moments.observe(running.copy(streamId = "", messages = listOf(user, failed)), 8_100).isEmpty())
        val passive = Message(id = "note-1", role = "assistant", text = "Skill created", displayKind = "learning")
        assertTrue(moments.observe(ChatState(sessionId = "s1", messages = listOf(user, failed, passive)), 9_000).isEmpty())
    }

    @Test fun aNotReadyPlaceholderNeverBuzzesWhenHistoryLands() {
        val first = BeaconChatMoments()
        assertTrue("the empty reconnect placeholder is quiet", first.observe(ChatState(sessionId = "s", status = "Saved copy · reconnecting", projectionReady = false), 0).isEmpty())
        val oldFailed = Message(id = "f-old", role = "assistant", text = "old failure", displayKind = "failed_turn")
        val waiting = JSONObject().put("approval_id", "a-old")
        val ready = ChatState(sessionId = "s", messages = listOf(oldFailed), approval = waiting)
        assertTrue("history landing holds no moment for old rows or waiting prompts", first.observe(ready, 100).isEmpty())
        val newFailed = Message(id = "f-new", role = "assistant", text = "new failure", displayKind = "failed_turn")
        assertEquals(listOf(ChatHapticMoment.Failed), first.observe(ready.copy(messages = listOf(oldFailed, newFailed)), 200))
        // A not-ready blip mid-stream is quiet and restarts the watch clock, even when it carries the same cached stream.
        val fired = mutableListOf<BeaconHaptic>()
        val haptics = BeaconHaptics(true, clock = { 0 }) { fired += it }
        val blipTracker = BeaconChatMoments()
        val user = Message(id = "u1", role = "user", text = "Hello")
        val reply = Message(id = "a1", role = "assistant", text = "Done")
        val running = ChatState(sessionId = "s2", messages = listOf(user), streamId = "stream-1")
        assertTrue(blipTracker.observe(running, 1_000).isEmpty())
        applyChatMoments(blipTracker.observe(running.copy(projectionReady = false), 5_000), haptics)
        applyChatMoments(blipTracker.observe(running.copy(liveText = "partial"), 5_100), haptics)
        val done = running.copy(streamId = "", messages = listOf(user, reply))
        applyChatMoments(blipTracker.observe(done, 7_100), haptics)
        assertTrue("a not-ready blip leaves no finished buzz from a stale clock", fired.isEmpty())
    }
}
