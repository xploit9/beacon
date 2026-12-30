package dev.hermes.android.agentphone

import android.content.Context
import android.content.ContextWrapper
import dev.hermes.android.core.Scope
import dev.hermes.android.ui.AgentPhoneLiveView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Row 247: Look offers watch mode on payment questions while the card's clock and expiry keep running. */
class PayLookTest {
    private val now = 1_800_000_000_000L
    private fun record(kind: ApprovalKind = ApprovalKind.Action, risk: ApprovalRisk? = ApprovalRisk.Payment, amount: String = "12.40") =
        AgentApproval("1".padStart(32, '0'), kind, now, risk = risk, amount = amount)

    private fun source(path: String): String {
        val root = listOf(".", "app", "beacon-android/app").map(::File).first { File(it, "src/main/assets/native-locales.json").isFile }
        return File(root, "src/main/java/dev/hermes/android/$path").readText().replace("\r\n", "\n")
    }

    @Test fun onlyPaymentQuestionsOfferLookWhileTheyAreAsking() {
        val payment = record()
        assertTrue(payLookOffered(payment, CardPhase.Asking))
        assertTrue(payLookOffered(record(risk = ApprovalRisk.Unlabeled, amount = "12.40"), CardPhase.Asking))
        for (risk in listOf(ApprovalRisk.Unlabeled, ApprovalRisk.Send, ApprovalRisk.Delete, ApprovalRisk.Install, ApprovalRisk.Account, ApprovalRisk.Other))
            if (risk == ApprovalRisk.Unlabeled) assertFalse(payLookOffered(record(risk = risk, amount = ""), CardPhase.Asking))
            else assertFalse("risk: $risk", payLookOffered(record(risk = risk), CardPhase.Asking))
        assertFalse(payLookOffered(record(risk = ApprovalRisk.Payment), CardPhase.Sending(true)))
        assertFalse(payLookOffered(record(risk = ApprovalRisk.Payment), CardPhase.Sending(false)))
        assertFalse(payLookOffered(record(risk = ApprovalRisk.Payment), CardPhase.Answered("Allowed", true)))
        assertFalse(payLookOffered(record(risk = ApprovalRisk.Payment), CardPhase.Problem("Ended", retry = true)))
        assertFalse(payLookOffered(record(risk = ApprovalRisk.Payment), CardPhase.Problem("Ended", retry = false)))
        assertFalse(payLookOffered(record(kind = ApprovalKind.NewLogin, risk = ApprovalRisk.Payment), CardPhase.Asking))
    }

    @Test fun theClockAndExpiryKeepRunningBehindWatch() {
        assertTrue(payLookTimerActive(started = true, looking = false))
        assertTrue(payLookTimerActive(started = false, looking = true))
        assertTrue(payLookTimerActive(started = true, looking = true))
        assertFalse(payLookTimerActive(started = false, looking = false))
        assertTrue(payLookExpired(now, now))
        assertTrue(payLookExpired(now - 1, now))
        assertFalse(payLookExpired(now + 1, now))
    }

    @Test fun lookIntentIsWatchModeForItsOwnAccountAndProfileNeverControl() {
        val context: Context = object : ContextWrapper(null) {}
        assertNull(payLookIntent(context, null))

        val scope = Scope("https://example.com", "owner", "default")
        val extras = AgentPhoneLiveView.watchExtras(null, scope)
        assertTrue(AgentPhoneActivity.EXTRA_CONTROL !in extras)
        assertTrue(extras[AgentPhoneActivity.EXTRA_PROFILE] == "default")
        assertTrue(extras[AgentPhoneActivity.EXTRA_SCOPE] != null)
        assertNull(extras[AgentPhoneActivity.EXTRA_CONVERSATION])

        val code = source("agentphone/PayLook.kt")
        assertTrue(code.contains("scope?.let { AgentPhoneLiveView.intent(context, viewer = it) }"))
        assertTrue(code.contains("AgentPhoneLiveView.available(context)"))
        assertFalse(code.contains("EXTRA_CONTROL"))
        assertFalse(code.contains("AgentPhoneActivity.intent"))
    }

    @Test fun openingLookLeavesTheQuestionAloneAndTheWatcherKeepsTickingBehindIt() {
        val activity = source("agentphone/AgentApprovalActivity.kt")
        val openLook = activity.substringAfter("private fun openLook()").substringBefore("override fun onStart()")
        assertTrue(openLook.contains("val intent = payLookIntent(this, model.lookScope()) ?: return"))
        assertTrue(openLook.contains("model.lookOpened()"))
        assertTrue(openLook.contains("runCatching { startActivity(intent) }.onFailure { model.lookReturned() }"))
        for (forbidden in listOf("finish()", "model.close()", "model.answer")) assertFalse(forbidden, openLook.contains(forbidden))

        val start = activity.substringAfter("override fun onStart()").substringBefore("override fun onStop()")
        assertTrue(start.contains("if (!locked) model.lookReturned()"))
        // 270: the clock and Hermes' answers wait for the unlock, then run as before.
        val unlocked = activity.substringAfter("LaunchedEffect(locked) {").substringBefore("override fun onNewIntent(")
        assertTrue(unlocked.substringAfter("if (!locked) {").substringBefore("}").let { "model.watch(lifecycle)" in it && "model.lookReturned()" in it })
        assertTrue(activity.contains("fun lookScope(): Scope? = link?.scope"))
        assertTrue(activity.contains("fun lookOpened() { looking.value = true }"))
        assertTrue(activity.contains("fun lookReturned() { if (looking.value) { looking.value = false; render() } }"))

        val watcher = activity.substringAfter("internal class ApprovalWatcher").substringBefore("internal class ApprovalDialogModel")
        assertTrue(watcher.contains("combine(lifecycle.currentStateFlow, looking)"))
        assertTrue(watcher.contains("payLookTimerActive(state.isAtLeast(Lifecycle.State.STARTED), look)"))
        assertTrue(watcher.contains("if (!active) return@collectLatest"))
        assertTrue(activity.contains("render()"))
        val lines = watcher.lines().map { it.trim() }
        assertTrue(lines.indexOf("onTick(initial && fresh)") in 1 until lines.indexOf("delay(TICK_MS)"))
        assertTrue(activity.contains("fun watch(lifecycle: Lifecycle)"))

        val screen = activity.substringAfter("AgentApprovalCard(ui.card, onAnswer, onClose")
        assertTrue(screen.contains(", onShown, onLook)"))
        val card = source("agentphone/AgentApprovalCard.kt")
        assertTrue(card.contains("if (ui.record.payment && onLook != null)"))
        assertTrue(card.contains("enabled = payLookOffered(ui.record, ui.phase) && ui.answerable && !sending"))
        assertTrue(card.contains("testTag(\"agent-approval-look\")"))
    }
}
