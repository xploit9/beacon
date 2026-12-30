package dev.hermes.android

import dev.hermes.android.core.copy
import dev.hermes.android.core.json
import dev.hermes.android.ui.backgroundModesHeight
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import androidx.compose.ui.unit.dp

/** Pass 2 review guards for reads, the single status frame, resume affordance and removed goal controls. */
class BackgroundUiS2ReviewTest {
    private val module = listOf(".", "app", "beacon-android/app").map(::File)
        .first { File(it, "src/main/assets/native-locales.json").isFile }

    private fun source(path: String) = File(module, "src/main/java/dev/hermes/android/$path").readText()

    @Test fun healthReadIsCachedExceptRightAfterPause() {
        val model = source("BeaconViewModel.kt")
        val read = model.substringAfter("private fun readDeliveryMode(").substringBefore("private val _reachNetwork")
        assertTrue(read.contains("fresh: Boolean = false"))
        assertTrue(read.contains("if (fresh) mapOf(\"fresh\" to \"1\") else emptyMap()"))
        assertTrue(read.contains("deliveryModeGate.readDue(skipIfRecent)"))
        assertTrue(model.contains("readDeliveryMode(skipIfRecent = true)"))
        assertEquals(1, Regex("readDeliveryMode\\(fresh = true\\)").findAll(model).count())
        assertTrue(model.contains("if (commandName == \"pause\") { deliveryRead?.cancel(); readDeliveryMode(fresh = true) }"))
    }

    @Test fun pauseBarUsesTheOneStatusFrameAnnouncesAndHidesResumeInReadOnlyChats() {
        val goalDock = source("ui/GoalDock.kt")
        val chat = source("ui/ChatScreen.kt")
        assertEquals(1, Regex("fun StatusStackCard\\(").findAll(goalDock + chat).count())
        assertTrue(goalDock.contains("StatusStackCard(Modifier.fillMaxWidth().testTag(\"chat-plan\"))"))
        assertTrue(chat.contains("GlobalPauseBar(reason: String, resumeEnabled: Boolean = true, onResume: () -> Unit)"))
        assertTrue(chat.contains("if (resumeEnabled) TextButton("))
        assertTrue(chat.contains("resumeEnabled = ui.connected && !readOnly"))
        assertTrue(chat.contains("liveRegion = LiveRegionMode.Polite"))
        assertTrue(chat.contains("StatusStackCard(Modifier.widthIn(max = 840.dp).fillMaxWidth()"))
        assertTrue(chat.contains("heightIn(max = backgroundModesHeight(windowHeight))"))
        assertTrue(chat.contains("windowHeight = windowHeight"))
        assertTrue(chat.contains(".testTag(\"chat-modes\")"))
        assertEquals(96f, backgroundModesHeight(384.dp).value)
        assertEquals(240f, backgroundModesHeight(960.dp).value)
        assertFalse(chat.contains("SessionModeCard"))
    }

    @Test fun loopAndHeartbeatUseTheViewModelPathAndGoalUnwaitIsGone() {
        val chat = source("ui/ChatScreen.kt")
        val plan = source("SessionPlan.kt")
        assertTrue(chat.contains("BackgroundModesBlock(plan, controlBusy, controlFailure"))
        assertFalse(chat.contains("BackgroundModesBlock(observed.value.plan, controlBusy, controlFailure"))
        assertTrue(chat.contains("vm.controlGoal(viewed, action)"))
        assertFalse(chat.contains("sessionControlRequest"))
        assertFalse(chat.contains("session.control.read"))
        assertFalse(chat.contains("goal.unwait"))
        assertFalse(plan.contains("goal.unwait"))
        assertTrue(controlActionAccepted("loop.pause", json("loop" to json("status" to "paused"))))
    }

    @Test fun aFinishedLoopCannotOfferAnUntargetedStop() {
        val plan = ChatPlan().withControl(json("loop" to json("status" to "done", "prompt" to "Finished checks"),
            "heartbeat" to json("status" to "active", "prompt" to "Old heartbeat")))
        val done = requireNotNull(plan.loop)
        assertFalse(loopStopAvailable(done))
        assertTrue(loopStopAvailable(done.copy().put("status", "paused")))
        assertTrue(loopStopAvailable(done.copy().put("status", "active")))
    }

    @Test fun theLoopsOwnEffectiveCadenceCapAndConditionSurviveDisk() {
        val loop = json("status" to "active", "prompt" to "Check for rain", "mode" to "fixed", "interval_seconds" to 95,
            "times" to 3, "until" to "When the rain lets up", "next_due_at" to 1_800_000_000L)
        val saved = decodeChatPlan(encodeChatPlan(ChatPlan().withControl(json("loop" to loop, "revision" to "control-1"))))
        assertEquals(95, saved.loop?.getInt("interval_seconds"))
        assertEquals(3, saved.loop?.getInt("times"))
        assertEquals("When the rain lets up", saved.loop?.getString("until"))
    }

    @Test fun aPrintedControlNeedsBothAReceiptAndItsState() {
        val set = json("type" to "exec", "output" to "↻ Loop set (every 1m): check the mail\nRuns twice.")
        val active = json("loop" to json("status" to "active", "prompt" to "check the mail"))
        assertEquals("loop.set", printedControl("loop", "1m check the mail", set))
        assertTrue(printedControlConfirmed("loop.set", active))
        assertFalse(printedControlConfirmed("loop.set", json("loop" to JSONObject.NULL)))
        assertFalse(printedControlConfirmed("loop.set", null))
        assertEquals(null, printedControl("loop", "status", set))
        assertEquals(null, printedControl("loop", "1m check the mail", set.copy().put("error", true)))
        assertEquals(null, printedControl("loop", "pause", json("type" to "exec", "output" to "No loop set.")))
        assertEquals("loop.pause", printedControl("hb", "pause", json("type" to "exec", "output" to "⏸ Loop paused: check the mail")))
        assertTrue(printedControlConfirmed("loop.pause", json("loop" to JSONObject.NULL, "heartbeat" to json("status" to "paused"))))
        assertTrue(printedControlConfirmed("loop.stop", json("loop" to JSONObject.NULL)))
        assertFalse(printedControlConfirmed("loop.stop", json("loop" to JSONObject.NULL, "heartbeat" to json("status" to "active"))))
        assertTrue(printedControlConfirmed("goal.pause", json("goal" to json("status" to "paused"))))
    }

    @Test fun backgroundControlNeverClaimsAGoalAction() {
        val chat = source("ui/ChatScreen.kt")
        assertTrue(controlActionAccepted("heartbeat.clear", json("heartbeat" to JSONObject.NULL)))
        assertFalse(controlActionAccepted("goal.pause", json("goal" to json("status" to "paused"))))
        assertFalse(controlActionAccepted("goal.unwait", json("goal" to json("status" to "active"))))
        assertTrue(chat.contains("error(\"Couldn't update. Try again.\")") || modelText().contains("error(\"Couldn't update. Try again.\")"))
        assertFalse(modelText().contains("Hermes didn't confirm the control."))
    }

    private fun modelText() = source("BeaconViewModel.kt")

    @Test fun delayedStopChecksAccountScopeRatherThanTheViewedChat() {
        assertTrue(source("ui/ChatScreen.kt").contains("vm.client?.scope != viewed.copy(session = \"\")"))
    }

    @Test fun deliveryModeGateReusesOnlyRecentReturns() {
        var now = 1_000_000L
        val gate = DeliveryModeGate({ now }, 120_000L)
        assertTrue(gate.readDue(true))
        assertTrue(gate.readDue(false))
        gate.finished()
        assertFalse(gate.readDue(true))
        assertTrue(gate.readDue(false))
        now += 60_000
        assertFalse(gate.readDue(true))
        now += 60_000
        assertTrue(gate.readDue(true))
        now = 999_999L
        assertTrue(gate.readDue(true))
    }
}
