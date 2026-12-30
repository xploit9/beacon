package dev.hermes.android.phone

import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import dev.hermes.android.BeaconApplication
import dev.hermes.android.CallToolApprovalDialog
import dev.hermes.android.PromptGuard
import dev.hermes.android.PromptSettleWindow
import dev.hermes.android.core.Scope
import dev.hermes.android.ui.HermesPhoneApproval
import dev.hermes.android.ui.NativeLocalization
import dev.hermes.android.ui.PhoneCallCountdownDialog
import dev.hermes.android.ui.rememberCountdownRun
import dev.hermes.android.voice.CallToolApproval
import dev.hermes.android.voice.PhoneApprovalText
import dev.hermes.android.voice.PhoneVoiceBridge
import dev.hermes.android.voice.callCardAnsweredAt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** The card for a call placed from a live call: who and which number, "Calling in 3, 2, 1", a large Cancel, Call now. */
class PhoneCallCountdownUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val answers = mutableListOf<String>()
    private var phoneLocked = false
    // The phone's elapsed clock when the card was asked; the test clock starts there and moves with the compose clock.
    private val asked = 100_000L
    private val approval = CallToolApproval(
        "r1", "p".repeat(32), "phone_call", """{"number":"+966501234567"}""", allowCall = false,
        phone = PhoneApprovalText("Call Mona Test", "+966501234567", "", "", countdown = 3, askedAt = asked),
    )
    /** The request as the call keeps it: a countdown that stops goes from here. */
    private var kept by mutableStateOf(approval)

    private fun show(card: CallToolApproval = approval) {
        kept = card
        compose.mainClock.autoAdvance = false
        compose.setContent {
            NativeLocalization("en") {
                MaterialTheme(colorScheme = darkColorScheme()) { PhoneCallCountdownDialog(kept, { answers += it }, now = { asked + compose.mainClock.currentTime }, locked = { phoneLocked },
                    onStop = { kept = kept.copy(phone = kept.phone!!.copy(countdown = 0)) }) }
            }
        }
        compose.mainClock.advanceTimeByFrame()
    }

    @Test fun itShowsWhoAndTheFullNumberWithACountdownAndTwoButtons() {
        show()
        compose.onNodeWithTag("phone-countdown-who").assertIsDisplayed().assertTextEquals("Call Mona Test")
        compose.onNodeWithTag("phone-countdown-number").assertIsDisplayed().assertTextEquals("+966501234567")
        compose.onNodeWithTag("phone-countdown-title").assertTextEquals("Calling in 3 s")
        compose.onNodeWithTag("phone-countdown-cancel").assertIsDisplayed().assertTextContains("Cancel")
        compose.onNodeWithTag("phone-countdown-now").assertIsDisplayed().assertTextContains("Call now")
    }

    @Test fun theCountdownReadsThreeTwoOneAndThenAnswersYesOnce() {
        show()
        compose.mainClock.advanceTimeBy(1_100)
        compose.onNodeWithTag("phone-countdown-title").assertTextEquals("Calling in 2 s")
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("phone-countdown-title").assertTextEquals("Calling in 1 s")
        assertEquals("not before the end", emptyList<String>(), answers)
        compose.mainClock.advanceTimeBy(1_200)
        assertEquals(listOf("approve"), answers)
        compose.mainClock.advanceTimeBy(5_000)
        assertEquals(listOf("approve"), answers)
    }

    @Test fun cancelAnswersNoAndTheCountdownStops() {
        show()
        compose.mainClock.advanceTimeBy(1_000)
        compose.onNodeWithTag("phone-countdown-cancel").performClick()
        assertEquals(listOf("deny"), answers)
        compose.mainClock.advanceTimeBy(5_000)
        assertEquals(listOf("deny"), answers)
    }

    /** Row 497: a stray tap beside the card said no, and no call counted down for five minutes after it. */
    @Test fun aTapBesideTheCountdownIsNoAnswer() {
        show()
        compose.mainClock.advanceTimeBy(500)
        val window = compose.activity.window.decorView
        shell("input tap ${window.width / 2} ${window.height / 10}")
        compose.waitForIdle()
        assertEquals("beside the card", emptyList<String>(), answers)
        compose.mainClock.advanceTimeBy(3_500)
        assertEquals("the countdown went on", listOf("approve"), answers)
    }

    /** Row 492: the last answer's tap, repeated, must not place a call nobody has read; Cancel is free at once. */
    @Test fun rightAfterAnAnswerCallNowWaitsAndCancelDoesNot() {
        val window = PromptGuard.windowMs
        try {
            PromptGuard.windowMs = 20_000
            callCardAnsweredAt = SystemClock.elapsedRealtime()
            show()
            compose.onNodeWithTag("phone-countdown-now").performClick()
            assertEquals("a tap on Call now", emptyList<String>(), answers)
            compose.onNodeWithTag("phone-countdown-cancel").performClick()
            assertEquals(listOf("deny"), answers)
        } finally { PromptGuard.windowMs = window; callCardAnsweredAt = 0L }
    }

    @Test fun spokenCancelStopsTheHermesCountdownWhenThePluginIsOffline() {
        compose.mainClock.autoAdvance = false
        val context = compose.activity
        val owner = Scope("https://example.com", "owner", "live")
        val decisions = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) {
                decisions += approved
                throw java.io.IOException("fixture offline")
            }
            override suspend fun result(id: String, result: JSONObject) = error("No call should run")
            override suspend fun state(state: JSONObject) = Unit
        }
        val elapsed = { asked + compose.mainClock.currentTime }
        val engine = HermesPhoneEngine(RealPhoneTools(context), link, HandledRequests(mutableMapOf(), { true }, elapsed), elapsed, { true })
        val request = HermesPhoneRequest("3".repeat(32), "phone_call", JSONObject().put("number", "+12025550101"), asked + 60_000)
        val card = PhoneCard(listOf(PhoneLine("Call a saved contact")), target = "+12025550101", savedContact = true)
        val held = HermesPhoneEngine.Card(request, PhonePrepared(request.tool, request.args, card), countdown = 3, askedAt = asked)
        val shown = HermesPhoneCard(owner, held, engine)
        val pending = MutableStateFlow(listOf(shown))
        val bridge = PhoneVoiceBridge(context, PhoneOrigin.LiveCall, account = owner, cancelHermesCall = { actor, countdownOnly ->
            HermesPhoneRequests.cancelCall(context, actor, now = elapsed, pending = pending, countdownOnly = countdownOnly)
        })

        compose.setContent {
            NativeLocalization("en") {
                MaterialTheme(colorScheme = darkColorScheme()) { HermesPhoneApproval(shown, elapsed) }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("phone-countdown-title").assertIsDisplayed()
        assertTrue(runBlocking { bridge.call("voice-cancel", "phone_cancel", JSONObject(), {}).getBoolean("cancelled") })

        compose.mainClock.advanceTimeBy(5_000)
        compose.onNodeWithTag("phone-countdown-title").assertDoesNotExist()
        compose.onNodeWithTag("phone-request-note").assertTextEquals("Hermes didn't answer. Try again.")
        assertEquals(listOf(false), decisions)
    }

    @Test fun aNotificationDenyThatMissedHermesCannotStartACountdownWhenBeaconOpens() = runBlocking {
        compose.mainClock.autoAdvance = false
        val context = compose.activity
        val owner = Scope("https://example.com", "owner", "live")
        val attempts = AtomicInteger()
        val results = AtomicInteger()
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) {
                attempts.incrementAndGet()
                throw java.io.IOException("fixture offline")
            }
            override suspend fun result(id: String, result: JSONObject) { results.incrementAndGet() }
            override suspend fun state(state: JSONObject) = Unit
        }
        val elapsed = { asked + compose.mainClock.currentTime }
        val engine = HermesPhoneEngine(RealPhoneTools(context), link, HandledRequests(mutableMapOf(), { true }, elapsed), elapsed, { true })
        val request = HermesPhoneRequest("5".repeat(32), "phone_call", JSONObject().put("number", "+12025550101"), asked + 60_000)
        val card = PhoneCard(listOf(PhoneLine("Call a saved contact")), target = "+12025550101", savedContact = true)
        val held = HermesPhoneEngine.Card(request, PhonePrepared(request.tool, request.args, card), countdown = 3, askedAt = asked)
        val shown = HermesPhoneCard(owner, held, engine)

        assertEquals("Hermes could not be reached, so the request stays", PhoneOutcome.Retry, HermesPhoneRequests.deny(context, shown))
        assertEquals(1, attempts.get())
        assertTrue("the deny ended the countdown before Beacon is opened", shown.countdownAnswered)
        compose.setContent {
            NativeLocalization("en") {
                MaterialTheme(colorScheme = darkColorScheme()) { HermesPhoneApproval(shown, elapsed) }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.onNodeWithTag("phone-countdown-title").assertDoesNotExist()
        compose.onNodeWithTag("phone-countdown-now").assertDoesNotExist()
        compose.onNodeWithTag("phone-request-allow").assertIsDisplayed()
        compose.onNodeWithTag("phone-request-deny").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_000)
        assertEquals("a denied request must not be approved by a timer", 0, results.get())
        assertEquals("only the failed deny reached Hermes", 1, attempts.get())
    }

    /** A call Hermes asked for, counting down on screen; [decide] is what Hermes says to the owner's answer. */
    private fun countingCard(decisions: MutableList<Boolean>, decide: () -> Unit): HermesPhoneCard {
        compose.mainClock.autoAdvance = false
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) { decisions += approved; decide() }
            override suspend fun result(id: String, result: JSONObject) = error("No call should run")
            override suspend fun state(state: JSONObject) = Unit
        }
        val elapsed = { asked + compose.mainClock.currentTime }
        val engine = HermesPhoneEngine(RealPhoneTools(compose.activity), link, HandledRequests(mutableMapOf(), { true }, elapsed), elapsed, { true })
        val request = HermesPhoneRequest("9".repeat(32), "phone_call", JSONObject().put("number", "+12025550101"), asked + 60_000)
        val prepared = PhonePrepared(request.tool, request.args, PhoneCard(listOf(PhoneLine("Call a saved contact")), target = "+12025550101", savedContact = true))
        val shown = HermesPhoneCard(Scope("https://example.com", "owner", "live"), HermesPhoneEngine.Card(request, prepared, countdown = 3, askedAt = asked), engine)
        compose.setContent {
            NativeLocalization("en") {
                MaterialTheme(colorScheme = darkColorScheme()) { HermesPhoneApproval(shown, elapsed) }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithTag("phone-countdown-title").assertTextEquals("Calling in 3 s")
        return shown
    }

    // Row 72, countdownOver: a countdown whose request was refused, ran out or is gone leaves the screen; it never rests on "Calling in 0".
    @Test fun aCountdownRefusedInTheShadeBecomesThePlainCardAndNeverCalls() {
        val decisions = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val card = countingCard(decisions) { throw java.io.IOException("fixture offline") }
        assertEquals(PhoneOutcome.Retry, runBlocking { HermesPhoneRequests.deny(compose.activity, card) })
        repeat(5) { compose.mainClock.advanceTimeBy(1_000); compose.waitForIdle() }
        assertEquals("the timer never answers a refused call", listOf(false), decisions)
        compose.onNodeWithTag("phone-countdown-title").assertDoesNotExist()
        compose.onNodeWithTag("phone-request-allow").assertIsDisplayed()
        compose.onNodeWithTag("phone-request-deny").assertIsDisplayed()
    }

    @Test fun aCountdownWhoseRequestRanOutSaysSo() = endedCountdown(expired = true)
    @Test fun aCountdownWhoseRequestIsGoneSaysSo() = endedCountdown(expired = false)

    private fun endedCountdown(expired: Boolean) {
        val decisions = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        countingCard(decisions) { throw PhoneRequestGone(expired) }
        compose.onNodeWithTag("phone-countdown-cancel").performClick()
        compose.waitUntil("Hermes' answer reaches the card", 5_000) {
            compose.mainClock.advanceTimeByFrame()
            compose.onAllNodesWithTag("phone-request-note").fetchSemanticsNodes().isNotEmpty()
        }
        compose.mainClock.advanceTimeBy(5_000)
        compose.onNodeWithTag("phone-countdown-title").assertDoesNotExist()
        compose.onNodeWithTag("phone-request-note").assertTextEquals("This request expired.")
        compose.onNodeWithTag("phone-request-close").assertIsDisplayed()
        assertEquals("one answer, and it was no", listOf(false), decisions)
    }

    @Test fun spokenCancelDeniesTheVisiblePlainHermesCardAmongTwo() = runBlocking {
        compose.mainClock.autoAdvance = false
        val context = compose.activity
        val owner = Scope("https://example.com", "owner", "live")
        val decisions = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Boolean>>()
        val results = AtomicInteger()
        val link = object : PhoneLink {
            override suspend fun pending() = JSONObject()
            override suspend fun decide(id: String, approved: Boolean) { decisions += id to approved }
            override suspend fun result(id: String, result: JSONObject) { results.incrementAndGet() }
            override suspend fun state(state: JSONObject) = Unit
        }
        val elapsed = { asked + compose.mainClock.currentTime }
        val engine = HermesPhoneEngine(RealPhoneTools(context), link, HandledRequests(mutableMapOf(), { true }, elapsed), elapsed, { true })
        fun card(digit: String): HermesPhoneCard {
            val request = HermesPhoneRequest(digit.repeat(32), "phone_call", JSONObject().put("number", "+12025550101"), asked + 60_000)
            val card = PhoneCard(listOf(PhoneLine("Call a saved contact")), target = "+12025550101", savedContact = true)
            val held = HermesPhoneEngine.Card(request, PhonePrepared(request.tool, request.args, card), countdown = 0, askedAt = asked)
            return HermesPhoneCard(owner, held, engine)
        }
        val first = card("7")
        val second = card("8")
        val pending = MutableStateFlow(listOf(first, second))
        val bridge = PhoneVoiceBridge(context, PhoneOrigin.LiveCall, account = owner, cancelHermesCall = { actor, countdownOnly ->
            HermesPhoneRequests.cancelCall(context, actor, now = elapsed, locked = { false }, pending = pending,
                countdownOnly = countdownOnly)
        })

        compose.setContent {
            NativeLocalization("en") {
                MaterialTheme(colorScheme = darkColorScheme()) { HermesPhoneApproval(second, elapsed) }
            }
        }
        compose.mainClock.advanceTimeByFrame()
        compose.waitForIdle()
        compose.onNodeWithTag("phone-countdown-title").assertDoesNotExist()
        compose.onNodeWithTag("phone-request-allow").assertIsDisplayed()
        compose.onNodeWithTag("phone-request-deny").assertIsDisplayed()

        assertTrue(bridge.call("voice-cancel", "phone_cancel", JSONObject(), {}).getBoolean("cancelled"))
        assertEquals("the plain card on screen is the one denied", listOf(second.request.id to false), decisions)
        assertEquals(0, results.get())
    }

    @Test fun callNowAnswersYesAtOnceAndOnlyOnce() {
        show()
        compose.onNodeWithTag("phone-countdown-now").performClick()
        assertEquals(listOf("approve"), answers)
        compose.mainClock.advanceTimeBy(5_000)
        assertEquals(listOf("approve"), answers)
    }

    @Test fun aCardThatWaitedBeforeItWasDrawnShowsTheOrdinaryAllowDenyCardAndNeverCountsDown() {
        // The screen was off for 20 seconds: nothing is placed by itself, the owner taps.
        show(approval.copy(phone = approval.phone!!.copy(askedAt = asked - 20_000)))
        compose.onNodeWithTag("phone-countdown-title").assertDoesNotExist()
        compose.onNodeWithTag("phone-countdown-now").assertDoesNotExist()
        compose.onNodeWithTag("beacon-tool-allow").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(10_000)
        assertEquals("no countdown ends by itself", emptyList<String>(), answers)
        dev.hermes.android.ui.awaitCallCardStill()
        compose.onNodeWithTag("beacon-tool-deny").performClick()
        assertEquals(listOf("deny"), answers)
    }

    private fun assertPlainCard(label: String) {
        assertEquals("$label: nothing is answered", emptyList<String>(), answers)
        compose.onNodeWithTag("phone-countdown-title").assertDoesNotExist()
        compose.onNodeWithTag("beacon-tool-allow").assertIsDisplayed()
        compose.onNodeWithTag("beacon-tool-deny").assertIsDisplayed()
    }

    /** Row 497: the lock is no answer. The countdown is over for good, and a tap meant for its Cancel does not come down on Allow. */
    @Test fun thePhoneLockingOnARunningCountdownLeavesThePlainCardForTheTap() {
        val wait = PromptSettleWindow.ms
        try {
            PromptSettleWindow.ms = 20_000
            show()
            compose.mainClock.advanceTimeBy(1_000)
            phoneLocked = true
            compose.mainClock.advanceTimeBy(500)
            assertPlainCard("locked")
            compose.onNodeWithTag("beacon-tool-allow").performClick()
            assertPlainCard("a tap as the card changes")
            phoneLocked = false
            compose.mainClock.advanceTimeBy(10_000)
            assertPlainCard("unlocked again")
            assertEquals("The countdown is gone from the request itself", 0, kept.phone!!.countdown)
            PromptSettleWindow.ms = 0
            compose.onNodeWithTag("beacon-tool-allow").performClick()
            assertEquals(listOf("approve"), answers)
        } finally { PromptSettleWindow.ms = wait }
    }

    @Test fun aCountdownFirstDrawnOnALockedPhoneIsThePlainCardAndStaysItAfterTheUnlock() {
        phoneLocked = true
        show()
        assertPlainCard("the first frame")
        phoneLocked = false
        compose.mainClock.advanceTimeBy(10_000)
        assertPlainCard("after the unlock")
        assertEquals(0, kept.phone!!.countdown)
    }

    private fun shell(command: String) = ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)).use { it.readBytes() }

    /** The power button: the screen goes off under the card, stays off for longer than the countdown and comes back. */
    private fun screenOffAndOn() {
        val power = compose.activity.getSystemService(PowerManager::class.java)
        fun await(what: String, reached: () -> Boolean) {
            val until = SystemClock.elapsedRealtime() + 15_000
            while (!reached()) { check(SystemClock.elapsedRealtime() < until) { "$what did not happen" }; Thread.sleep(50) }
        }
        try {
            shell("input keyevent KEYCODE_SLEEP")
            await("The screen going off") { !power.isInteractive && !compose.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
            compose.mainClock.advanceTimeBy(4_000)
        } finally { shell("input keyevent KEYCODE_WAKEUP"); shell("wm dismiss-keyguard") }
        await("The card coming back") { power.isInteractive && compose.activity.lifecycle.currentState == Lifecycle.State.RESUMED }
        compose.mainClock.advanceTimeBy(4_000)
        compose.waitForIdle()
    }

    /** Another window comes [over] Beacon for longer than the countdown, by the phone's clock and the test's, and goes again. */
    private fun awayAndBack(over: Lifecycle.State) {
        compose.activityRule.scenario.moveToState(over)
        Thread.sleep(3_500)
        compose.mainClock.advanceTimeBy(4_000)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.mainClock.advanceTimeBy(4_000)
        compose.waitForIdle()
    }

    /** Row 497, as the app draws it from the call's own state: [reached] neither dials nor says no, and the call keeps that. */
    private fun assertTheCallKeepsThePlainCard(reached: () -> Unit) {
        val calls = (compose.activity.applicationContext as BeaconApplication).calls
        check(!calls.state.value.active && calls.service == null) { "Never replace an active real call" }
        val before = calls.state.value
        try {
            compose.mainClock.autoAdvance = false
            calls.update { it.copy(toolApprovals = listOf(approval.copy(phone = approval.phone!!.copy(askedAt = SystemClock.elapsedRealtime())))) }
            compose.setContent {
                val state by calls.state.collectAsState()
                NativeLocalization("en") { MaterialTheme(colorScheme = darkColorScheme()) { state.toolApprovals.firstOrNull()?.let { CallToolApprovalDialog(it) { choice -> answers += choice } } } }
            }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithTag("phone-countdown-title").assertIsDisplayed()
            reached()
            assertEquals("Nothing is answered", emptyList<String>(), answers)
            assertEquals(0, calls.state.value.toolApprovals.single().phone!!.countdown)
        } finally { calls.update { before } }
    }

    @Test fun theScreenGoingOffStopsTheCountdownInTheCallItself() = assertTheCallKeepsThePlainCard { screenOffAndOn(); assertPlainCard("the screen back on") }

    /** Folding or turning the phone builds the screen anew. That said no for him, and no call counted down for five minutes. */
    @Test fun foldingOrTurningThePhoneIsNoAnswer() = assertTheCallKeepsThePlainCard { compose.activityRule.scenario.recreate() }

    /** Leaving is never a no: Home during "Calling in 3" said no for him. */
    @Test fun leavingBeaconLeavesTheCallForTheTap() = assertTheCallKeepsThePlainCard { awayAndBack(Lifecycle.State.CREATED); assertPlainCard("back in Beacon") }

    @Test fun homeDuringTheCountdownLeavesTheCallForTheTap() = assertTheCallKeepsThePlainCard {
        val task = compose.activity.getSystemService(android.app.ActivityManager::class.java).appTasks.first { it.taskInfo?.taskId == compose.activity.taskId }
        try {
            shell("input keyevent KEYCODE_HOME")
            compose.waitUntil(20_000) { !compose.activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) }
            compose.mainClock.advanceTimeBy(4_000)
        } finally { task.moveToFront() }
        compose.waitUntil(20_000) { compose.activity.lifecycle.currentState == Lifecycle.State.RESUMED }
        compose.mainClock.advanceTimeBy(4_000)
        assertPlainCard("back from Home")
    }

    /** Beacon still shows under Android's question for a permission, but nobody can press Cancel there. */
    @Test fun aCountdownThatEndsUnderAnotherWindowLeavesTheCallForTheTap() = assertTheCallKeepsThePlainCard { awayAndBack(Lifecycle.State.STARTED); assertPlainCard("in front again") }

    /** Row 497: the same for a call Hermes asked for. */
    @Test fun theScreenGoingOffLeavesHermesCallForTheTap() = assertHermesCallWaits { screenOffAndOn() }
    @Test fun leavingBeaconLeavesHermesCallForTheTap() = assertHermesCallWaits { awayAndBack(Lifecycle.State.CREATED) }

    private fun assertHermesCallWaits(reached: () -> Unit) {
        val decisions = java.util.concurrent.CopyOnWriteArrayList<Boolean>()
        val card = countingCard(decisions) {}
        reached()
        assertEquals("Hermes is told nothing", emptyList<Boolean>(), decisions.toList())
        compose.onNodeWithTag("phone-countdown-title").assertDoesNotExist()
        compose.onNodeWithTag("phone-request-allow").assertIsDisplayed()
        assertTrue("The request itself keeps it", card.countdownAnswered)
    }

    @Test fun aCardWithNoCountdownGetsNoRunEvenWhenItIsFresh() {
        var run: Any? = "not composed"
        compose.setContent {
            run = rememberCountdownRun(approval.copy(phone = approval.phone!!.copy(countdown = 0)), { answers += it }, now = { asked })
        }
        compose.waitForIdle()
        assertNull("a card that asked for no countdown does not get a one-second one", run)
        assertEquals(emptyList<String>(), answers)
    }

    @Test fun aCardThatWasNeverStampedAlsoWaitsForTheTap() {
        show(approval.copy(phone = approval.phone!!.copy(askedAt = 0)))
        compose.onNodeWithTag("phone-countdown-title").assertDoesNotExist()
        compose.onNodeWithTag("beacon-tool-allow").assertIsDisplayed()
        compose.mainClock.advanceTimeBy(10_000)
        assertEquals(emptyList<String>(), answers)
    }

    @Test fun aNumberWithoutAContactNameStillShowsInFull() {
        show(approval.copy(phone = PhoneApprovalText("Call +442071234567", "", "Opens the dialer. You press call.", "", countdown = 3, askedAt = asked)))
        compose.onNodeWithTag("phone-countdown-who").assertTextEquals("Call +442071234567")
        compose.onNodeWithTag("phone-countdown-title").assertTextEquals("Calling in 3 s")
    }
}
