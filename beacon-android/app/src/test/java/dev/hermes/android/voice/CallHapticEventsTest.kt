package dev.hermes.android.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.flow.MutableStateFlow

/** Row 67: live, approval and line-drop transitions buzz once with three distinct haptic kinds. */
class CallHapticEventsTest {
    private fun observe(tracker: CallHapticTracker, call: CallState): List<String> =
        tracker.observe(call).map { it.name }

    @Test fun theThreeCallEventsUseDistinctSystemHapticsEvenWhenTheScreenIsClosed() {
        val effects = CallHapticEvent.entries.map(::callHapticEffect)
        assertEquals("three different buzz patterns", 3, effects.toSet().size)
    }

    @Test fun aDisabledPhoneMakesNoVibrateCall() {
        val fired = mutableListOf<Int>()
        performCallHaptic(CallHapticEvent.Approval, enabled = false) { fired += it }
        assertTrue("no buzz when touch feedback is off", fired.isEmpty())
        performCallHaptic(CallHapticEvent.Approval, enabled = true) { fired += it }
        assertEquals(listOf(callHapticEffect(CallHapticEvent.Approval)), fired)
    }

    @Test fun aCallTransitionReachesTheHapticSinkFromTheControllerRule() {
        val state = MutableStateFlow(CallState())
        val tracker = CallHapticTracker()
        val lock = Any()
        val fired = mutableListOf<CallHapticEvent>()
        applyCallChange(lock, state, tracker, {
            it.copy(active = true, state = "listening", startStages = 4, callId = "call-wired", liveAt = 1L)
        }) { fired += it }
        assertEquals(listOf(CallHapticEvent.Live), fired)
        assertEquals("listening", state.value.state)
        val approval = CallToolApproval("request-wired", "proposal-wired", "notes_search", "{}")
        applyCallChange(lock, state, tracker, { it.copy(toolApprovals = listOf(approval)) }) { fired += it }
        assertEquals(listOf(CallHapticEvent.Live, CallHapticEvent.Approval), fired)
        applyCallChange(lock, state, tracker, { it.copy(state = "reconnecting") }) { fired += it }
        assertEquals(listOf(CallHapticEvent.Live, CallHapticEvent.Approval, CallHapticEvent.Dropped), fired)
    }

    @Test fun snapshotsFireEachTransitionOnlyOnce() {
        val tracker = CallHapticTracker()
        val startup = CallState(active = true, state = "connecting", callId = "call-67")
        assertTrue("startup is not a drop", observe(tracker, startup).isEmpty())
        val live = startup.copy(state = "listening", startStages = 4, liveAt = 10L)
        assertEquals(listOf("Live"), observe(tracker, live))
        assertEquals("a changed live snapshot is not a second live event", emptyList<String>(), observe(tracker, live.copy(remoteSpeaking = true)))

        val approval = CallToolApproval("request-67", "proposal-67", "notes_search", "{}")
        val withApproval = live.copy(toolApprovals = listOf(approval))
        assertEquals(listOf("Approval"), observe(tracker, withApproval))
        assertEquals("updating the same approval does not buzz again", emptyList<String>(), observe(tracker, withApproval.copy(toolApprovals = listOf(approval.copy(busy = true)))))

        val dropped = withApproval.copy(state = "reconnecting")
        assertEquals(listOf("Dropped"), observe(tracker, dropped))
        assertEquals("repeated reconnect snapshots stay quiet", emptyList<String>(), observe(tracker, dropped.copy(error = "Reconnecting after a drop")))
    }

    @Test fun severalApprovalsInOneSnapshotDoNotRepeatOnTheNextUpdate() {
        val tracker = CallHapticTracker()
        val live = CallState(active = true, state = "listening", startStages = 4, callId = "call-67b")
        val first = CallToolApproval("request-1", "proposal-1", "notes_search", "{}")
        val second = CallToolApproval("request-2", "proposal-2", "calendar", "{}")
        val both = live.copy(toolApprovals = listOf(first, second))
        assertEquals(listOf("Live", "Approval"), observe(tracker, both))
        assertEquals("an unrelated update must not rediscover the second approval", emptyList<String>(), observe(tracker, both.copy(userSpeaking = true)))
    }
}
